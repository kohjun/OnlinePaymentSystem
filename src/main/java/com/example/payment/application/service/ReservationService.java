package com.example.payment.application.service;

import com.example.payment.domain.exception.ReservationException;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.model.reservation.InventoryReservation;
import com.example.payment.domain.model.reservation.ReservationStatus;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.infrastructure.persistence.redis.repository.CacheService;
import com.example.payment.infrastructure.util.IdGenerator;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 개선된 재고 예약 서비스
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ReservationService {

    private final CacheService cacheService;
    private final ResourceReservationService redisReservationService;
    private final InventoryReservationRecordRepository reservationRecordRepository;
    private final InventorySyncIssueService inventorySyncIssueService;

    private static final int DEFAULT_RESERVATION_TTL_SECONDS = 300; // 5분

    @Data
    @AllArgsConstructor
    public static class ReservationResult {
        private InventoryReservation reservation;
    }

    public ReservationResult reserveInventory(
            String transactionId,
            String productId,
            String customerId,
            Integer quantity,
            String clientId) {

        log.info("[Phase 1] Starting inventory reservation: txId={}, productId={}, customerId={}, quantity={}",
                transactionId, productId, customerId, quantity);

        String reservationId = IdGenerator.generateReservationId();
        String lockKey = "inventory:" + productId;

        try {
            // ===================================
            // 1. Redis에서 재고 선점 (Lua 스크립트)
            // ===================================
            boolean success;
            try {
                success = redisReservationService.reserveResource(
                        lockKey,
                        quantity,
                        Duration.ofSeconds(DEFAULT_RESERVATION_TTL_SECONDS),
                        reservationId
                );
            } catch (ResourceReservationInfrastructureException unknownResult) {
                // 응답만 못 받았을 뿐 Redis에서는 선점됐거나 뒤늦게 선점될 수 있다.
                returnAbandonedHold(reservationId, productId, quantity);
                throw unknownResult;
            }

            if (!success) {
                String message = "Redis 재고 선점 실패";
                log.warn("Inventory reservation failed: txId={}, productId={}, reason={}",
                        transactionId, productId, message);
                return null;
            }

            // ===================================
            // 2. 도메인 객체 생성
            // ===================================
            InventoryReservation reservation = InventoryReservation.builder()
                    .reservationId(reservationId)
                    .productId(productId)
                    .customerId(customerId)
                    .quantity(quantity)
                    .status(ReservationStatus.RESERVED)
                    .createdAt(LocalDateTime.now())
                    .expiresAt(LocalDateTime.now().plusMinutes(5))
                    .build();

            try {
                reservationRecordRepository.saveAndFlush(InventoryReservationRecord.builder()
                        .reservationId(reservation.getReservationId())
                        .productId(reservation.getProductId())
                        .customerId(reservation.getCustomerId())
                        .quantity(reservation.getQuantity())
                        .status(reservation.getStatus().name())
                        .expiresAt(reservation.getExpiresAt())
                        .createdAt(reservation.getCreatedAt())
                        .build());
            } catch (RuntimeException databaseFailure) {
                returnAbandonedHold(reservationId, productId, quantity);
                throw databaseFailure;
            }

            // ===================================
            // 3. 캐시에 저장 (메타데이터 포함)
            // ===================================
            String cacheKey = "reservation:" + reservationId;
            cacheService.cacheData(cacheKey, reservation, DEFAULT_RESERVATION_TTL_SECONDS);

            String txMappingKey = "tx_reservation:" + transactionId;
            cacheService.cacheData(txMappingKey, reservationId, DEFAULT_RESERVATION_TTL_SECONDS);

            log.info("[Phase 1] Inventory reservation succeeded: txId={}, reservationId={}, productId={}",
                    transactionId, reservationId, productId);

            return new ReservationResult(reservation);

        } catch (Exception e) {
            log.error("[Phase 1] Error during inventory reservation: txId={}, productId={}, customerId={}",
                    transactionId, productId, customerId, e);
            throw new ReservationException("재고 선점 실패", e);
        }
    }

    /**
     * 실패한 요청의 Redis 선점을 되돌린다. 되돌리지 못하면 대사 작업이 이어받도록 기록을 남긴다.
     *
     * 예약 번호를 요청마다 새로 만들고 재시도에 다시 쓰지 않으므로, 실패한 즉시 취소 표시를 남겨도 된다.
     * 호출한 쪽이 원래 실패를 그대로 던질 수 있도록 여기서는 예외를 던지지 않는다.
     */
    private void returnAbandonedHold(String reservationId, String productId, int quantity) {
        try {
            redisReservationService.releaseUncertainResource("inventory:" + productId, quantity, reservationId);
        } catch (RuntimeException releaseFailure) {
            try {
                inventorySyncIssueService.record(reservationId, productId, quantity,
                        "ROLLBACK_RELEASE_REQUIRED", releaseFailure);
                log.warn("Redis hold release queued: reservationId={}, productId={}, quantity={}",
                        reservationId, productId, quantity, releaseFailure);
            } catch (RuntimeException recordFailure) {
                // Redis와 DB가 모두 응답하지 않는다. 남은 단서가 이 로그뿐이므로 되돌리는 데 필요한 값을 모두 남긴다.
                recordFailure.addSuppressed(releaseFailure);
                log.error("Redis hold may be leaked and could not be recorded: reservationId={}, productId={}, quantity={}",
                        reservationId, productId, quantity, recordFailure);
            }
        }
    }

    /**
     * 개선: 예약 취소 - 트랜잭션 ID 주입
     */
    public boolean cancelReservation(String transactionId, String reservationId, String customerId) {
        try {
            log.info("🟠 Cancelling reservation: txId={}, reservationId={}, customerId={}",
                    transactionId, reservationId, customerId);

            InventoryReservation reservation = getReservation(reservationId);
            if (reservation == null) {
                log.warn("Reservation not found: reservationId={}", reservationId);
                return false;
            }

            if (!customerId.equals(reservation.getCustomerId()) && !"SYSTEM".equals(customerId)) {
                log.warn("Customer ID mismatch: reservationId={}, expected={}, actual={}",
                        reservationId, reservation.getCustomerId(), customerId);
                return false;
            }

            if (!reservation.canBeCancelled()) {
                log.warn("Reservation cannot be cancelled: reservationId={}, status={}",
                        reservationId, reservation.getStatus());
                return false;
            }

            String resourceKey = "inventory:" + reservation.getProductId();
            int quantityToRelease = reservation.getQuantity();

            boolean cancelled = redisReservationService.releaseResource(resourceKey, quantityToRelease, reservation.getReservationId());

            if (cancelled) {
                reservation.setStatus(ReservationStatus.CANCELLED);
                reservationRecordRepository.findById(reservationId).ifPresent(record -> {
                    record.setStatus(ReservationStatus.CANCELLED.name());
                    reservationRecordRepository.save(record);
                });

                String cacheKey = "reservation:" + reservationId;
                cacheService.cacheData(cacheKey, reservation, DEFAULT_RESERVATION_TTL_SECONDS);

                log.info("Reservation cancelled: txId={}, reservationId={}",
                        transactionId, reservationId);
                return true;

            } else {
                log.warn("Failed to cancel reservation in Redis: reservationId={}", reservationId);
                return false;
            }

        } catch (Exception e) {
            log.error("Error cancelling reservation: txId={}, reservationId={}",
                    transactionId, reservationId, e);
            throw new ReservationException("Failed to cancel inventory reservation", e);
        }
    }

    /**
     * 예약 조회
     */
    public InventoryReservation getReservation(String reservationId) {
        try {
            String cacheKey = "reservation:" + reservationId;
            InventoryReservation cachedData = cacheService.getCachedObject(cacheKey, InventoryReservation.class);

            if (cachedData != null) {
                log.debug("Reservation found in cache: reservationId={}", reservationId);
                return cachedData;
            }

            InventoryReservation reservation = reservationRecordRepository.findById(reservationId)
                    .map(this::toDomainReservation)
                    .orElse(null);
            if (reservation != null) {
                cacheService.cacheData(cacheKey, reservation, DEFAULT_RESERVATION_TTL_SECONDS);
                log.debug("Reservation found in Postgres: reservationId={}", reservationId);
                return reservation;
            }

            log.debug("Reservation not found: reservationId={}", reservationId);
            return null;

        } catch (Exception e) {
            log.error("Error getting reservation: reservationId={}", reservationId, e);
            throw new ReservationException("Failed to read inventory reservation", e);
        }
    }

    /**
     * 예약 상태를 'CONFIRMED'로 업데이트하고 캐시를 갱신
     */
    public void confirmReservationStatus(InventoryReservation reservation) {
        if (reservation == null) {
            throw new ReservationException("Cannot confirm a null inventory reservation");
        }

        InventoryReservationRecord record = reservationRecordRepository.findById(reservation.getReservationId())
                .orElseThrow(() -> new ReservationException(
                        "Inventory reservation record not found: " + reservation.getReservationId()));
        record.setStatus(ReservationStatus.CONFIRMED.name());
        reservationRecordRepository.saveAndFlush(record);

        reservation.setStatus(ReservationStatus.CONFIRMED);
        String cacheKey = "reservation:" + reservation.getReservationId();
        cacheService.cacheData(cacheKey, reservation, DEFAULT_RESERVATION_TTL_SECONDS);
        log.info("Reservation status set to CONFIRMED and re-cached: {}", reservation.getReservationId());
    }

    private String buildEntityIdsJson(String reservationId, String orderId, String paymentId) {
        return String.format(
                "{\"reservationId\":\"%s\",\"orderId\":\"%s\",\"paymentId\":\"%s\"}",
                reservationId != null ? reservationId : "null",
                orderId != null ? orderId : "null",
                paymentId != null ? paymentId : "null"
        );
    }

    private String buildReservationJson(String reservationId, String productId,
                                        String customerId, Integer quantity, String status) {
        return String.format(
                "{\"reservationId\":\"%s\",\"productId\":\"%s\",\"customerId\":\"%s\"," +
                        "\"quantity\":%d,\"status\":\"%s\",\"timestamp\":\"%s\"}",
                reservationId, productId, customerId, quantity, status, LocalDateTime.now()
        );
    }

    private InventoryReservation toDomainReservation(InventoryReservationRecord record) {
        return InventoryReservation.builder()
                .reservationId(record.getReservationId())
                .productId(record.getProductId())
                .customerId(record.getCustomerId())
                .quantity(record.getQuantity())
                .status(ReservationStatus.valueOf(record.getStatus()))
                .createdAt(record.getCreatedAt())
                .expiresAt(record.getExpiresAt())
                .build();
    }
}
