package com.example.payment.application.service;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryHoldService {

    private final ResourceReservationService resourceReservationService;
    private final InventoryRepository inventoryRepository;
    private final InventoryReservationRecordRepository reservationRepository;
    private final InventorySyncIssueService inventorySyncIssueService;
    private final InventoryReleasePolicy releasePolicy;
    private final com.example.payment.domain.repository.InventorySyncIssueRepository syncIssues;
    private final ReservationAuthorizationFence authorizationFence;

    /**
     * 재고 부족은 호출자가 처리할 수 있는 업무 결과라 바깥 트랜잭션을 롤백 전용으로 만들지 않는다.
     * 그 대신 이 예외를 던지는 경로는 DB를 바꾸지 않고 Redis 선점도 스스로 되돌려야 한다.
     */
    @Transactional(noRollbackFor = InsufficientInventoryException.class)
    public InventoryReservationRecord hold(String reservationId, String productId, String customerId,
                                           int quantity, LocalDateTime expiresAt, String origin,
                                           String sourceType, String sourceId) {
        InventoryReservationRecord existing = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (existing != null) {
            validateExisting(existing, productId, customerId, quantity);
            if ("RESERVED".equals(existing.getStatus()) || "CONFIRMED".equals(existing.getStatus())) {
                return existing;
            }
            throw new IllegalStateException("INVENTORY_HOLD_NOT_ACTIVE: " + reservationId);
        }

        Duration ttl = Duration.between(LocalDateTime.now(), expiresAt);
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("Inventory hold expiry must be in the future.");
        }
        boolean reserved = resourceReservationService.reserveResource(
                inventoryKey(productId), quantity, ttl, reservationId);
        if (!reserved) {
            throw new InsufficientInventoryException(productId, quantity);
        }
        releaseRedisOnRollback(reservationId, productId, quantity);

        // 아래에서 실패하면 예약 행 자체가 남지 않으므로 DB에 다시 반영할 것이 없다. Redis 선점만 되돌린다.
        Inventory inventory = inventoryRepository.findByIdForUpdate(productId)
                .orElseThrow(() -> new IllegalStateException("Inventory not found: " + productId));
        if (inventory.getAvailableQuantity() < quantity) {
            log.warn("Redis granted a hold the database cannot back: productId={}, quantity={}, databaseAvailable={}",
                    productId, quantity, inventory.getAvailableQuantity());
            releaseRedisHold(reservationId, productId, quantity);
            throw new InsufficientInventoryException(productId, quantity);
        }
        inventory.setAvailableQuantity(inventory.getAvailableQuantity() - quantity);
        inventory.setReservedQuantity(inventory.getReservedQuantity() + quantity);
        inventoryRepository.saveAndFlush(inventory);

        return reservationRepository.saveAndFlush(newReservation(reservationId, productId, customerId, quantity,
                expiresAt, origin, sourceType, sourceId));
    }

    private InventoryReservationRecord newReservation(String reservationId, String productId, String customerId,
                                                      int quantity, LocalDateTime expiresAt, String origin,
                                                      String sourceType, String sourceId) {
        return InventoryReservationRecord.builder()
                .reservationId(reservationId)
                .productId(productId)
                .customerId(customerId)
                .quantity(quantity)
                .status("RESERVED")
                .authorizationState("NOT_STARTED")
                .origin(origin)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .expiresAt(expiresAt)
                .createdAt(LocalDateTime.now())
                .build();
    }

    /**
     * 만료된 낙찰 예약이 쥔 재고를 다음 순위의 새 예약으로 넘긴다.
     *
     * 풀었다가 다시 잡으면 안 된다. Redis 반환은 커밋 뒤에만 하므로 같은 트랜잭션의 {@link #hold}에는 늘 품절로
     * 보인다. 수량은 그대로 두고 예약의 주인만 바꾸고, Redis에도 커밋 뒤에 한 번에 옮긴다.
     *
     * @throws InsufficientInventoryException 만료 정리 작업이 먼저 푼 재고가 이미 팔려 넘길 것이 없을 때.
     *                                        바깥 트랜잭션은 계속 커밋할 수 있다.
     */
    @Transactional(noRollbackFor = InsufficientInventoryException.class)
    public InventoryReservationRecord handOver(String expiredReservationId, String reservationId,
                                               String customerId, LocalDateTime expiresAt, String origin,
                                               String sourceType, String sourceId) {
        InventoryReservationRecord expired = reservationRepository.findByIdForUpdate(expiredReservationId)
                .orElseThrow(() -> new IllegalStateException("INVENTORY_HOLD_NOT_FOUND: " + expiredReservationId));
        if (!mayExpireOffer(expired)) {
            throw new IllegalStateException("INVENTORY_HOLD_NOT_EXPIRABLE: " + expiredReservationId);
        }
        String productId = expired.getProductId();
        int quantity = expired.getQuantity();
        if (!"RESERVED".equals(expired.getStatus())) {
            return holdReleasedStock(reservationId, productId, customerId, quantity, expiresAt,
                    origin, sourceType, sourceId);
        }

        expired.setStatus("EXPIRED");
        reservationRepository.saveAndFlush(expired);
        InventoryReservationRecord successor = reservationRepository.saveAndFlush(newReservation(reservationId,
                productId, customerId, quantity, expiresAt, origin, sourceType, sourceId));
        // 커밋 뒤 Redis 반영이 실패해도 재조정 작업이 이어서 처리하도록 같은 트랜잭션에 남긴다.
        syncIssues.save(com.example.payment.domain.entity.InventorySyncIssue.builder()
                .issueId("HAND-OVER-" + java.util.UUID.nameUUIDFromBytes(
                        reservationId.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .reservationId(reservationId).replacedReservationId(expiredReservationId)
                .productId(productId).quantity(quantity)
                .issueType("HAND_OVER_REDIS_REQUIRED").status("PENDING").attemptCount(0).build());
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    try {
                        resourceReservationService.handOverResource(inventoryKey(productId), quantity,
                                expiredReservationId, reservationId);
                    } catch (RuntimeException failure) {
                        log.warn("Redis hand-over queued: from={}, to={}", expiredReservationId, reservationId);
                    }
                }
            });
        }
        return successor;
    }

    /**
     * 만료 정리 작업이 먼저 풀어 둔 재고는 이미 판매 가능 수량이라 다른 구매자와 경쟁해서 다시 잡는다.
     * DB에는 있는데 Redis만 모자라면 반영이 늦은 것일 뿐 품절이 아니므로, 롤백시켜 다음 주기에 다시 시도하게 한다.
     */
    private InventoryReservationRecord holdReleasedStock(String reservationId, String productId, String customerId,
                                                         int quantity, LocalDateTime expiresAt, String origin,
                                                         String sourceType, String sourceId) {
        try {
            return hold(reservationId, productId, customerId, quantity, expiresAt, origin, sourceType, sourceId);
        } catch (InsufficientInventoryException shortage) {
            Inventory inventory = inventoryRepository.findById(productId).orElseThrow();
            if (inventory.getAvailableQuantity() >= quantity) {
                throw new IllegalStateException("INVENTORY_REDIS_PROJECTION_PENDING: " + productId, shortage);
            }
            throw shortage;
        }
    }

    @Transactional
    public InventoryReservationRecord claim(String reservationId, String intentId,
                                            String productId, String customerId, int quantity) {
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new IllegalStateException("INVENTORY_HOLD_NOT_FOUND: " + reservationId));
        validateExisting(reservation, productId, customerId, quantity);
        if (!"RESERVED".equals(reservation.getStatus())) {
            throw new IllegalStateException("INVENTORY_HOLD_NOT_ACTIVE: " + reservationId);
        }
        if (!reservation.getExpiresAt().isAfter(LocalDateTime.now())) {
            throw new IllegalStateException("INVENTORY_HOLD_EXPIRED: " + reservationId);
        }
        if (reservation.getClaimedIntentId() != null
                && !reservation.getClaimedIntentId().equals(intentId)) {
            throw new IllegalStateException("INVENTORY_HOLD_ALREADY_CLAIMED: " + reservationId);
        }
        reservation.setClaimedIntentId(intentId);
        return reservationRepository.save(reservation);
    }

    @Transactional
    public InventoryReservationRecord confirm(String reservationId, String orderId, String paymentId) {
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new IllegalStateException("INVENTORY_HOLD_NOT_FOUND: " + reservationId));
        if ("CONFIRMED".equals(reservation.getStatus())) {
            return reservation;
        }
        if (!"RESERVED".equals(reservation.getStatus())) {
            throw new IllegalStateException("INVENTORY_HOLD_NOT_ACTIVE: " + reservationId);
        }
        if (!resourceReservationService.confirmResource(
                inventoryKey(reservation.getProductId()), reservation.getQuantity(), reservationId)) {
            throw new IllegalStateException("Inventory confirmation requires reconciliation");
        }
        try {
            reservation.setStatus("CONFIRMED");
            reservation.setOrderId(orderId);
            reservation.setPaymentId(paymentId);
            reservationRepository.saveAndFlush(reservation);

            Inventory inventory = inventoryRepository.findByIdForUpdate(reservation.getProductId())
                    .orElseThrow(() -> new IllegalStateException("Inventory not found: " + reservation.getProductId()));
            inventory.setReservedQuantity(Math.max(0,
                    inventory.getReservedQuantity() - reservation.getQuantity()));
            inventoryRepository.saveAndFlush(inventory);
            return reservation;
        } catch (RuntimeException failure) {
            inventorySyncIssueService.record(reservationId, reservation.getProductId(), reservation.getQuantity(),
                    "CONFIRM_DB_APPLY_REQUIRED", failure);
            throw failure;
        }
    }

    @Transactional
    public boolean release(String reservationId, String terminalStatus) {
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (reservation == null || !"RESERVED".equals(reservation.getStatus()) || !releasePolicy.mayRelease(reservation)) {
            return false;
        }
        return releaseLocked(reservation, terminalStatus);
    }

    /**
     * 낙찰 제안을 만료시켜도 되는지 본다. 예약 행을 잠그므로 true이면 이 트랜잭션이 끝날 때까지 결제가 시작되지 않는다.
     */
    @Transactional
    public boolean mayExpireOffer(String reservationId) {
        if (reservationId == null || reservationId.isBlank()) {
            return false;
        }
        return reservationRepository.findByIdForUpdate(reservationId).map(this::mayExpireOffer).orElse(false);
    }

    private boolean mayExpireOffer(InventoryReservationRecord reservation) {
        return switch (reservation.getStatus()) {
            case "RESERVED" -> releasePolicy.mayRelease(reservation);
            case "EXPIRED", "CANCELLED" -> true;
            default -> false;
        };
    }

    /** 넘겨받을 다음 순위가 없을 때 만료된 낙찰 재고를 판매 가능 수량으로 돌려놓는다. */
    @Transactional
    public boolean releaseForOfferExpiry(String reservationId) {
        if (!mayExpireOffer(reservationId)) {
            return false;
        }
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId).orElseThrow();
        return !"RESERVED".equals(reservation.getStatus()) || releaseLocked(reservation, "EXPIRED");
    }

    @Transactional
    public boolean compensate(String reservationId) {
        var reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        return compensateLocked(reservation);
    }

    @Transactional
    public boolean compensate(com.example.payment.application.temporal.ReservationWorkflowCommand command) {
        var reservation = reservationRepository.findByIdForUpdate(command.getReservationId()).orElse(null);
        if (reservation != null) authorizationFence.closeBeforeAuthorization(reservation, command);
        return compensateLocked(reservation);
    }

    private boolean compensateLocked(InventoryReservationRecord reservation) {
        if (reservation == null || java.util.Set.of("CANCELLED", "CANCELED", "EXPIRED", "RELEASED").contains(reservation.getStatus())) return false;
        if (!releasePolicy.mayRelease(reservation)) throw new IllegalStateException("Payment verification blocks inventory release");
        return releaseLocked(reservation, "CANCELLED");
    }

    private boolean releaseLocked(InventoryReservationRecord reservation, String terminalStatus) {
        String reservationId = reservation.getReservationId();
        boolean wasReserved = "RESERVED".equals(reservation.getStatus());
        reservation.setStatus(terminalStatus);
        reservationRepository.saveAndFlush(reservation);
        Inventory inventory = inventoryRepository.findByIdForUpdate(reservation.getProductId()).orElseThrow();
        if (wasReserved && inventory.getReservedQuantity() < reservation.getQuantity()) {
            throw new IllegalStateException("Inventory reserved count mismatch");
        }
        inventory.setAvailableQuantity(inventory.getAvailableQuantity() + reservation.getQuantity());
        if (wasReserved) inventory.setReservedQuantity(inventory.getReservedQuantity() - reservation.getQuantity());
        inventoryRepository.saveAndFlush(inventory);
        syncIssues.save(com.example.payment.domain.entity.InventorySyncIssue.builder()
                .issueId("RELEASE-" + java.util.UUID.nameUUIDFromBytes(reservationId.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .reservationId(reservationId).productId(reservation.getProductId()).quantity(reservation.getQuantity())
                .issueType("RELEASE_REDIS_REQUIRED").status("PENDING").attemptCount(0).build());
        // The durable projection commits with the DB release. Redis is only touched after commit.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    try {
                        resourceReservationService.releaseResource(inventoryKey(reservation.getProductId()),
                                reservation.getQuantity(), reservationId);
                    } catch (RuntimeException failure) {
                        log.warn("Redis release queued: reservationId={}", reservationId);
                    }
                }
            });
        }
        return true;
    }

    private void validateExisting(InventoryReservationRecord reservation, String productId,
                                  String customerId, int quantity) {
        if (!productId.equals(reservation.getProductId())
                || !customerId.equals(reservation.getCustomerId())
                || quantity != reservation.getQuantity()) {
            throw new IllegalStateException("INVENTORY_HOLD_CONFLICT: " + reservation.getReservationId());
        }
    }

    private void releaseRedisOnRollback(String reservationId, String productId, int quantity) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    releaseRedisHold(reservationId, productId, quantity);
                }
            }
        });
    }

    /** 이미 되돌린 선점이면 취소 스크립트가 수량을 바꾸지 않으므로 두 번 불려도 안전하다. */
    private void releaseRedisHold(String reservationId, String productId, int quantity) {
        try {
            resourceReservationService.releaseResource(inventoryKey(productId), quantity, reservationId);
        } catch (RuntimeException failure) {
            log.error("Failed to release Redis hold: reservationId={}", reservationId, failure);
            inventorySyncIssueService.record(reservationId, productId, quantity,
                    "ROLLBACK_RELEASE_REQUIRED", failure);
        }
    }

    private String inventoryKey(String productId) {
        return "inventory:" + productId;
    }

    public static class InsufficientInventoryException extends RuntimeException {
        public InsufficientInventoryException(String productId, int quantity) {
            super("INSUFFICIENT_STOCK: productId=" + productId + ", quantity=" + quantity);
        }
    }
}
