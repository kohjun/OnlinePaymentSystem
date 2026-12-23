package com.example.payment.infrastructure.util;

import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import tools.jackson.core.type.TypeReference;
import io.lettuce.core.RedisCommandExecutionException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class ResourceReservationService {

    private final RedisTemplate<String, Object> redisTemplate;
    @Qualifier("redisObjectMapper")
    private final ObjectMapper objectMapper;

    private final DefaultRedisScript<String> reserveScript;
    private final DefaultRedisScript<String> cancelScript;
    private final DefaultRedisScript<String> confirmScript;
    private final DefaultRedisScript<String> handOverScript;
    private static final DefaultRedisScript<String> RESTORE_CONFIRMED_SCRIPT = new DefaultRedisScript<>("""
            local quantity = tonumber(ARGV[1])
            local operationTtl = tonumber(ARGV[2])
            if redis.call('EXISTS', KEYS[2]) == 1 then
              return '0'
            end
            local total = tonumber(redis.call('HGET', KEYS[1], 'total'))
            local available = tonumber(redis.call('HGET', KEYS[1], 'available'))
            if total == nil or available == nil then
              return '-1'
            end
            -- 재고를 읽다 오류로 멈춰도 표시가 남지 않아야 재시도가 수량을 실제로 돌려준다.
            redis.call('SET', KEYS[2], '1', 'EX', operationTtl)
            local restored = math.min(total, available + quantity)
            redis.call('HSET', KEYS[1], 'available', restored)
            return tostring(restored - available)
            """, String.class);
    private static final DefaultRedisScript<String> CHANGE_CAPACITY_SCRIPT = new DefaultRedisScript<>("""
            local capacity = tonumber(ARGV[1])
            local total = tonumber(redis.call('HGET', KEYS[1], 'total'))
            local available = tonumber(redis.call('HGET', KEYS[1], 'available'))
            if total == nil or available == nil then
              redis.call('HSET', KEYS[1], 'total', capacity, 'available', capacity - tonumber(ARGV[2]),
                'reserved', tonumber(ARGV[3]))
              return '1'
            end
            local remaining = capacity - (total - available)
            if remaining < 0 then
              return '0'
            end
            redis.call('HSET', KEYS[1], 'total', capacity, 'available', remaining)
            return '1'
            """, String.class);
    /** 뒤늦게 실행되는 선점을 막는 취소 표시의 보존 기간. 끊긴 연결에 남은 명령이 처리되는 시간보다 넉넉히 길다. */
    private static final Duration CANCEL_MARKER_TTL = Duration.ofDays(1);
    private static final TypeReference<Map<String, Object>> SCRIPT_RESULT_TYPE = new TypeReference<>() {};

    /**
     * Lua 스크립트 인자와 결과는 문자열로 주고받는다.
     *
     * RedisTemplate은 값 직렬화기로 스크립트 인자까지 직렬화한다. 이 템플릿의
     * 값 직렬화기는 Jackson이라 문자열 인자가 따옴표째 전달됐고, 그 결과
     * 예약 키가 inventory:reservation:"RES-x" 형태로 저장되고 있었다.
     * 숫자 인자는 따옴표가 없어 멀쩡했기 때문에 오랫동안 드러나지 않았다.
     * 스크립트는 어차피 Redis에서 모든 ARGV를 문자열로 받고 필요할 때
     * tonumber()로 바꾸므로, 처음부터 문자열로 넘기는 편이 정확하다.
     */
    private static final RedisSerializer<String> SCRIPT_SERIALIZER = RedisSerializer.string();

    /**
     * 리소스 예약 (ReservationService에서 사용)
     * [수정] 3. ClassCastException 해결:
     * redisTemplate이 JSON을 역직렬화하여 Map(Object)으로 반환하므로,
     * String으로 받고 다시 파싱하는 대신, 반환된 Map을 직접 사용합니다.
     */
    public boolean reserveResource(String resourceKey, int quantity, Duration ttl, String reservationId) {
        try {
            List<String> keys = Collections.singletonList(resourceKey);
            long ttlSeconds = (ttl != null) ? ttl.getSeconds() : 0;

            Object rawResult = redisTemplate.execute(
                    reserveScript,
                    SCRIPT_SERIALIZER,
                    SCRIPT_SERIALIZER,
                    keys,
                    String.valueOf(quantity),
                    reservationId,
                    String.valueOf(ttlSeconds),
                    String.valueOf(System.currentTimeMillis())
            );

            Map<String, Object> result = readScriptResult(rawResult);

            log.debug("Reserve script result: {}", result);

            if (result != null && "SUCCESS".equals(result.get("status"))) {
                log.info("Resource reserved: key={}, quantity={}, available={}, reserved={}",
                        resourceKey, quantity, result.get("available"), result.get("reserved"));
                return true;
            } else if (isBusinessReservationFailure(result)) {
                log.warn("Reserve failed due to insufficient stock: key={}, code={}, message={}",
                        resourceKey,
                        result.get("code"),
                        result.get("message"));
                return false;
            } else {
                log.warn("Reserve failed: key={}, code={}, message={}",
                        resourceKey,
                        (result != null ? result.get("code") : "UNKNOWN"),
                        (result != null ? result.get("message") : "Null result from script"));
                throw infrastructureFailure("Reserve script failed", resourceKey, result);
            }

        } catch (Exception e) {
            log.error("Error reserving resource {}: {}", resourceKey, e.getMessage(), e);
            if (e instanceof ResourceReservationInfrastructureException infrastructureException) {
                throw infrastructureException;
            }
            throw redisFailure("Redis reservation failed: " + resourceKey, e);
        }
    }

    /**
     * 리소스 해제 (취소/롤백 시 사용). 선점된 적이 없는 예약이면 예외를 던진다.
     */
    public boolean releaseResource(String resourceKey, int quantity, String reservationId) {
        return cancelReservation(resourceKey, quantity, reservationId, Duration.ZERO);
    }

    /**
     * 응답을 받지 못해 실행됐는지 모르는 선점을 되돌린다.
     *
     * 예약이 없으면 취소 표시를 남겨, 이 취소보다 늦게 실행되는 선점이 수량을 줄이지 못하게 한다.
     * 표시가 남아 있는 동안 같은 예약 번호로는 다시 선점할 수 없다.
     *
     * @return 수량을 돌려줬거나 이미 취소된 예약이면 true, 선점이 실행되지 않아 돌려줄 것이 없으면 false
     */
    public boolean releaseUncertainResource(String resourceKey, int quantity, String reservationId) {
        return cancelReservation(resourceKey, quantity, reservationId, CANCEL_MARKER_TTL);
    }

    private boolean cancelReservation(String resourceKey, int quantity, String reservationId, Duration markerTtl) {
        try {
            List<String> keys = Collections.singletonList(resourceKey);

            Object rawResult = redisTemplate.execute(
                    cancelScript,
                    SCRIPT_SERIALIZER,
                    SCRIPT_SERIALIZER,
                    keys,
                    String.valueOf(quantity),
                    reservationId,
                    String.valueOf(markerTtl.toSeconds())
            );

            Map<String, Object> result = readScriptResult(rawResult);

            log.debug("Release script result: {}", result);

            if (result != null && "SUCCESS".equals(result.get("status"))) {
                log.info("Resource released: key={}, quantity={}, available={}, reserved={}",
                        resourceKey, quantity, result.get("available"), result.get("reserved"));
                return true;
            } else if (!markerTtl.isZero() && result != null && "RESERVATION_NOT_FOUND".equals(result.get("code"))) {
                log.info("No Redis reservation to release: key={}, reservationId={}", resourceKey, reservationId);
                return false;
            } else {
                log.warn("Release failed: key={}, code={}, message={}",
                        resourceKey,
                        (result != null ? result.get("code") : "UNKNOWN"),
                        (result != null ? result.get("message") : "Null result from script"));
                throw infrastructureFailure("Release script failed", resourceKey, result);
            }

        } catch (Exception e) {
            log.error("Error releasing resource {}: {}", resourceKey, e.getMessage(), e);
            if (e instanceof ResourceReservationInfrastructureException infrastructureException) {
                throw infrastructureException;
            }
            throw redisFailure("Redis reservation release failed: " + resourceKey, e);
        }
    }

    /**
     * 리소스 예약 확정
     */
    public boolean confirmResource(String resourceKey, int quantity, String reservationId) {
        try {
            List<String> keys = Collections.singletonList(resourceKey);

            Object rawResult = redisTemplate.execute(
                    confirmScript,
                    SCRIPT_SERIALIZER,
                    SCRIPT_SERIALIZER,
                    keys,
                    String.valueOf(quantity),
                    reservationId
            );

            Map<String, Object> result = readScriptResult(rawResult);

            log.debug("Confirm script result: {}", result);

            if (result != null && "SUCCESS".equals(result.get("status"))) {
                log.info("Resource confirmed: key={}, quantity={}, available={}, reserved={}",
                        resourceKey, quantity, result.get("available"), result.get("reserved"));
                return true;
            } else {
                log.warn("Confirm failed: key={}, code={}, message={}",
                        resourceKey,
                        (result != null ? result.get("code") : "UNKNOWN"),
                        (result != null ? result.get("message") : "Null result from script"));
                throw infrastructureFailure("Confirm script failed", resourceKey, result);
            }

        } catch (Exception e) {
            log.error("Error confirming resource {}: {}", resourceKey, e.getMessage(), e);
            if (e instanceof ResourceReservationInfrastructureException infrastructureException) {
                throw infrastructureException;
            }
            throw redisFailure("Redis reservation confirmation failed: " + resourceKey, e);
        }
    }

    /**
     * 예약이 쥔 수량을 다른 예약으로 옮긴다. 가용 수량은 바뀌지 않아 그 사이 다른 구매자가 끼어들 수 없다.
     */
    public boolean handOverResource(String resourceKey, int quantity, String fromReservationId, String toReservationId) {
        try {
            Map<String, Object> result = readScriptResult(redisTemplate.execute(
                    handOverScript,
                    SCRIPT_SERIALIZER,
                    SCRIPT_SERIALIZER,
                    Collections.singletonList(resourceKey),
                    String.valueOf(quantity),
                    fromReservationId,
                    toReservationId,
                    String.valueOf(System.currentTimeMillis())
            ));
            if (!"SUCCESS".equals(result.get("status"))) {
                throw infrastructureFailure("Hand-over script failed", resourceKey, result);
            }
            log.info("Resource handed over: key={}, quantity={}, from={}, to={}",
                    resourceKey, quantity, fromReservationId, toReservationId);
            return true;
        } catch (ResourceReservationInfrastructureException failure) {
            throw failure;
        } catch (Exception failure) {
            throw redisFailure("Redis reservation hand-over failed: " + resourceKey, failure);
        }
    }

    public boolean restoreConfirmedResource(String resourceKey, int quantity, String operationKey) {
        try {
            String rawRestored = redisTemplate.execute(
                    RESTORE_CONFIRMED_SCRIPT,
                    SCRIPT_SERIALIZER,
                    SCRIPT_SERIALIZER,
                    List.of(resourceKey, "inventory:restore-operation:" + operationKey),
                    String.valueOf(quantity),
                    String.valueOf(Duration.ofDays(30).toSeconds())
            );
            long restored = rawRestored != null ? Long.parseLong(rawRestored) : -1L;
            if (restored < 0) {
                throw new ResourceReservationRejectedException(
                        "Redis confirmed inventory restoration failed: " + resourceKey);
            }
            return true;
        } catch (ResourceReservationInfrastructureException failure) {
            throw failure;
        } catch (Exception failure) {
            throw redisFailure("Redis confirmed inventory restoration failed: " + resourceKey, failure);
        }
    }

    /**
     * 정원을 바꾸되 이미 잡힌 수량은 그대로 둔다. 바꿀 양이 아니라 최종 정원을 넘기므로 여러 번 실행해도 결과가 같다.
     * 키가 없으면 DB의 수량으로 새로 만든다.
     *
     * @return 이미 잡힌 수량보다 작아 바꾸지 않았으면 false
     */
    public boolean changeCapacity(String resourceKey, int capacity, int databaseTaken, int databaseReserved) {
        try {
            return "1".equals(redisTemplate.execute(
                    CHANGE_CAPACITY_SCRIPT,
                    SCRIPT_SERIALIZER,
                    SCRIPT_SERIALIZER,
                    List.of(resourceKey),
                    String.valueOf(capacity),
                    String.valueOf(databaseTaken),
                    String.valueOf(databaseReserved)
            ));
        } catch (Exception failure) {
            throw redisFailure("Redis capacity change failed: " + resourceKey, failure);
        }
    }

    /**
     * 재고 초기화
     */
    public void initializeResource(String resourceKey, int total, int available) {
        try {
            Map<String, Object> resourceData = new HashMap<>();
            resourceData.put("total", total);
            resourceData.put("available", available);
            resourceData.put("reserved", total - available);

            redisTemplate.opsForHash().putAll(resourceKey, resourceData);
            log.info("Resource initialized: key={}, total={}, available={}, reserved={}",
                    resourceKey, total, available, total - available);
        } catch (Exception e) {
            log.error("Error initializing resource {}: {}", resourceKey, e.getMessage());
            throw new ResourceReservationInfrastructureException(
                    "Redis inventory initialization failed: " + resourceKey, e);
        }
    }

    /**
     * 재고 상태 조회
     */
    public Map<String, Object> getResourceStatus(String resourceKey) {
        try {
            Map<Object, Object> entries = redisTemplate.opsForHash().entries(resourceKey);
            Map<String, Object> result = new HashMap<>();
            entries.forEach((k, v) -> result.put(k.toString(), v));
            return result;
        } catch (Exception e) {
            log.error("Error getting resource status {}: {}", resourceKey, e.getMessage());
            throw new ResourceReservationInfrastructureException(
                    "Redis inventory status read failed: " + resourceKey, e);
        }
    }

    /** 여러 리소스의 상태를 한 번의 왕복으로 읽는다. 결과는 요청한 키와 같은 순서이고, 없는 키는 빈 맵이다. */
    public List<Map<String, Object>> getResourceStatuses(List<String> resourceKeys) {
        if (resourceKeys.isEmpty()) {
            return List.of();
        }
        try {
            List<Object> results = redisTemplate.executePipelined(new SessionCallback<>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Object execute(RedisOperations<K, V> operations) {
                    resourceKeys.forEach(key -> operations.opsForHash().entries((K) key));
                    return null;
                }
            });
            return results.stream().map(entries -> {
                Map<String, Object> status = new HashMap<>();
                ((Map<?, ?>) entries).forEach((k, v) -> status.put(k.toString(), v));
                return status;
            }).toList();
        } catch (Exception e) {
            log.error("Error getting {} resource statuses: {}", resourceKeys.size(), e.getMessage());
            throw new ResourceReservationInfrastructureException("Redis inventory status batch read failed", e);
        }
    }

    private Map<String, Object> readScriptResult(Object rawResult) throws Exception {
        if (rawResult == null) {
            return Map.of("status", "ERROR", "code", "EMPTY_RESULT", "message", "Lua script returned no data");
        }
        if (rawResult instanceof Map<?, ?> mapResult) {
            return objectMapper.convertValue(mapResult, SCRIPT_RESULT_TYPE);
        }
        if (rawResult instanceof String stringResult) {
            if (stringResult.isBlank()) {
                return Map.of("status", "ERROR", "code", "EMPTY_RESULT", "message", "Lua script returned no data");
            }
            return objectMapper.readValue(stringResult, SCRIPT_RESULT_TYPE);
        }
        return objectMapper.convertValue(rawResult, SCRIPT_RESULT_TYPE);
    }

    private boolean isBusinessReservationFailure(Map<String, Object> result) {
        return result != null && "INSUFFICIENT_STOCK".equals(String.valueOf(result.get("code")));
    }

    private ResourceReservationInfrastructureException infrastructureFailure(String message, String resourceKey,
                                                                            Map<String, Object> result) {
        String code = result != null ? String.valueOf(result.get("code")) : "UNKNOWN";
        String detail = result != null ? String.valueOf(result.get("message")) : "Null result from script";
        return new ResourceReservationRejectedException(
                message + ": key=" + resourceKey + ", code=" + code + ", message=" + detail
        );
    }

    /**
     * Redis가 답하지 않은 실패를 따로 알린다.
     *
     * 예외 이름만으로는 나눌 수 없다. 끊긴 연결에서 REJECT_COMMANDS로 거절된 명령과 Redis가 오류로 답한
     * 명령(WRONGTYPE, LOADING 등)이 모두 RedisSystemException이 되므로 Lettuce 원인까지 본다.
     */
    private ResourceReservationInfrastructureException redisFailure(String message, Exception failure) {
        boolean noReply = failure instanceof DataAccessException redisError
                && !redisError.contains(RedisCommandExecutionException.class);
        return noReply
                ? new ResourceReservationUnreachableException(message, failure)
                : new ResourceReservationInfrastructureException(message, failure);
    }
}
