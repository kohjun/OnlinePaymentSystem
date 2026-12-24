package com.example.payment.infrastructure.util;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.GenericToStringSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 결제 시작, 입찰, 응모처럼 몰릴 수 있는 요청의 속도 제한기.
 * 서버마다 두는 토큰 버킷으로 순간 폭주를 먼저 막고, 모든 서버가 함께 쓰는 Redis 고정 윈도우로
 * 전체 요청 수와 클라이언트별 요청 수를 센다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RateLimiter {

    private static final String GLOBAL_KEY = "ratelimit:global";
    private static final Duration GLOBAL_WINDOW = Duration.ofSeconds(1);
    private static final long GLOBAL_MAX_REQUESTS = 1000;

    /**
     * 증가와 만료 설정을 한 번에 실행한다. 따로 보내면 그 사이의 장애로 만료 없는 카운터가 남고,
     * 한도를 넘긴 뒤에는 키를 지울 때까지 모든 요청이 거절된다. 만료가 없는 키를 만나면 값과 관계없이
     * 만료를 다시 걸어 이미 남아 있는 키도 스스로 풀리게 한다.
     */
    private static final DefaultRedisScript<Long> COUNT_IN_WINDOW = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if redis.call('PTTL', KEYS[1]) < 0 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);
    private static final RedisSerializer<String> ARGUMENT_SERIALIZER = RedisSerializer.string();
    private static final RedisSerializer<Long> COUNT_SERIALIZER = new GenericToStringSerializer<>(Long.class);

    private final RedisTemplate<String, Object> redisTemplate;

    private final ConcurrentHashMap<String, TokenBucket> localBuckets = new ConcurrentHashMap<>();

    private Clock clock = Clock.systemUTC();

    @Value("${app.rate-limit.capacity:10}")
    private int capacity;

    @Value("${app.rate-limit.refill-rate:2}")
    private int refillRate;

    @Value("${app.rate-limit.client-window-seconds:60}")
    private long clientWindowSeconds;

    @Value("${app.rate-limit.client-max-requests:120}")
    private long clientMaxRequests;

    @Value("${app.rate-limit.fail-closed:false}")
    private boolean failClosed;

    /**
     * 클라이언트 요청의 허용 여부 결정
     * @param clientId 요청 클라이언트 식별자
     * @return 요청 허용 여부
     */
    public boolean allowRequest(String clientId) {
        String normalizedClientId = clientId == null || clientId.isBlank() ? "anonymous" : clientId.trim();
        TokenBucket bucket = localBuckets.computeIfAbsent(normalizedClientId,
                key -> new TokenBucket(capacity, refillRate, clock.instant()));
        if (!bucket.tryConsume(clock.instant())) {
            log.warn("Local rate limit exceeded for client: {}", normalizedClientId);
            return false;
        }

        try {
            if (countInWindow(GLOBAL_KEY, GLOBAL_WINDOW) > GLOBAL_MAX_REQUESTS) {
                log.warn("Global rate limit exceeded");
                return false;
            }

            long clientCount = countInWindow("ratelimit:client:" + normalizedClientId,
                    Duration.ofSeconds(clientWindowSeconds));
            if (clientCount > clientMaxRequests) {
                log.warn("Redis rate limit exceeded for client: {}, count={}", normalizedClientId, clientCount);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Redis rate limiter unavailable: client={}, failClosed={}, reason={}",
                    normalizedClientId, failClosed, e.getMessage());
            return !failClosed;
        }
    }

    /** 가득 찬 버킷은 새 버킷과 같으므로 지워도 제한이 느슨해지지 않는다. 지우지 않으면 요청자 수만큼 쌓인다. */
    @Scheduled(fixedDelayString = "${app.rate-limit.eviction-delay-ms:60000}")
    public void evictIdleBuckets() {
        Instant now = clock.instant();
        localBuckets.values().removeIf(bucket -> bucket.isFull(now));
    }

    /**
     * 모든 서버가 함께 쓰는 숫자를 하나 올린다. 처음 센 때부터 {@code window}가 지나면 0부터 다시 센다.
     *
     * @return 이번을 포함해 지금까지 센 수
     */
    public long countInWindow(String key, Duration window) {
        Long count = redisTemplate.execute(COUNT_IN_WINDOW, ARGUMENT_SERIALIZER, COUNT_SERIALIZER,
                List.of(key), String.valueOf(window.toMillis()));
        if (count == null) {
            throw new IllegalStateException("Rate limit counter returned no value: " + key);
        }
        return count;
    }

    /**
     * 토큰 버킷 알고리즘 구현
     * - 일정 시간마다 토큰이 충전됨
     * - 요청마다 토큰을 소비
     * - 토큰이 없으면 요청 거부
     */
    private static class TokenBucket {
        private final int capacity;
        private final int refillRate;
        private int tokens;
        private Instant lastRefillTime;

        TokenBucket(int capacity, int refillRate, Instant now) {
            this.capacity = capacity;
            this.refillRate = refillRate;
            this.tokens = capacity; // 초기 상태는 가득 참
            this.lastRefillTime = now;
        }

        synchronized boolean tryConsume(Instant now) {
            refill(now);
            if (tokens > 0) {
                tokens--;
                return true;
            }
            return false;
        }

        synchronized boolean isFull(Instant now) {
            refill(now);
            return tokens >= capacity;
        }

        private void refill(Instant now) {
            long secondsSinceLastRefill = Duration.between(lastRefillTime, now).getSeconds();
            if (secondsSinceLastRefill > 0) {
                // 경과 시간에 비례해 토큰 충전
                tokens = (int) Math.min(capacity, tokens + secondsSinceLastRefill * refillRate);
                lastRefillTime = now;
            }
        }
    }
}
