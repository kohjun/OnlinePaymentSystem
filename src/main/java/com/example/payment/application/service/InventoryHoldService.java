package com.example.payment.application.service;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryHoldService {

    private static final String ACTIVE_SEAT_INDEX = "ux_inventory_reservations_active_seat";

    private final ResourceReservationService resourceReservationService;
    private final InventoryRepository inventoryRepository;
    private final InventoryReservationRecordRepository reservationRepository;
    private final InventorySyncIssueService inventorySyncIssueService;
    private final InventoryReleasePolicy releasePolicy;
    private final com.example.payment.domain.repository.InventorySyncIssueRepository syncIssues;
    private final ReservationAuthorizationFence authorizationFence;
    @Qualifier("inventoryReleaseExecutor")
    private final Executor inventoryReleaseExecutor;

    @Transactional(noRollbackFor = InsufficientInventoryException.class)
    public InventoryReservationRecord hold(String reservationId, String productId, String customerId,
                                           int quantity, LocalDateTime expiresAt, String origin,
                                           String sourceType, String sourceId) {
        return hold(reservationId, productId, customerId, quantity, expiresAt, origin, sourceType, sourceId, null);
    }

    /**
     * 지정 좌석은 재고 수량과 같은 행에 묶는다. Redis 좌석 선점은 결제가 끝나면 사라지므로,
     * 판매된 좌석을 막는 것은 이 행과 활성 좌석 유일 인덱스다.
     *
     * 재고 부족은 DB를 바꾸기 전에 판정하므로 호출자의 트랜잭션을 롤백시키지 않는다. 롤백 전용으로 표시하면
     * 경매 마감처럼 품절을 정상 결과로 저장하는 호출자가 커밋하지 못한다.
     */
    @Transactional(noRollbackFor = InsufficientInventoryException.class)
    public InventoryReservationRecord hold(String reservationId, String productId, String customerId,
                                           int quantity, LocalDateTime expiresAt, String origin,
                                           String sourceType, String sourceId, String seatId) {
        InventoryReservationRecord existing = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (existing != null) {
            validateExisting(existing, productId, customerId, quantity);
            if (!Objects.equals(seatId, existing.getSeatId())) {
                throw new IllegalStateException("INVENTORY_HOLD_CONFLICT: " + reservationId);
            }
            if ("RESERVED".equals(existing.getStatus()) || "CONFIRMED".equals(existing.getStatus())) {
                return existing;
            }
            throw new IllegalStateException("INVENTORY_HOLD_NOT_ACTIVE: " + reservationId);
        }

        Duration ttl = Duration.between(LocalDateTime.now(), expiresAt);
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("Inventory hold expiry must be in the future.");
        }
        // 응답을 받지 못해도 Redis가 선점을 나중에 실행할 수 있으므로, 부르기 전에 반환 콜백부터 등록한다.
        // 아래에서 실패하면 DB는 그대로이고 Redis 수량은 이 콜백이 되돌린다. 되돌리지 못한 경우만 동기화 작업으로 남긴다.
        AtomicReference<HoldProgress> progress = new AtomicReference<>(HoldProgress.REDIS_UNKNOWN);
        releaseRedisUnlessHeld(reservationId, productId, quantity, progress);
        boolean reserved = resourceReservationService.reserveResource(
                inventoryKey(productId), quantity, ttl, reservationId);
        if (!reserved) {
            progress.set(HoldProgress.SOLD_OUT);
            throw new InsufficientInventoryException(productId, quantity);
        }
        progress.set(HoldProgress.REDIS_RESERVED);

        Inventory inventory = inventoryRepository.findByIdForUpdate(productId)
                .orElseThrow(() -> new IllegalStateException("Inventory not found: " + productId));
        if (inventory.getAvailableQuantity() < quantity) {
            throw new InsufficientInventoryException(productId, quantity);
        }
        inventory.setAvailableQuantity(inventory.getAvailableQuantity() - quantity);
        inventory.setReservedQuantity(inventory.getReservedQuantity() + quantity);
        inventoryRepository.saveAndFlush(inventory);

        try {
            InventoryReservationRecord reservation = reservationRepository.saveAndFlush(InventoryReservationRecord.builder()
                    .reservationId(reservationId)
                    .productId(productId)
                    .customerId(customerId)
                    .quantity(quantity)
                    .status("RESERVED")
                    .authorizationState("NOT_STARTED")
                    .origin(origin)
                    .sourceType(sourceType)
                    .sourceId(sourceId)
                    .seatId(seatId)
                    .expiresAt(expiresAt)
                    .createdAt(LocalDateTime.now())
                    .build());
            progress.set(HoldProgress.HELD);
            return reservation;
        } catch (DataIntegrityViolationException failure) {
            if (isActiveSeatConflict(failure)) {
                throw new SeatAlreadyReservedException(seatId, failure);
            }
            throw failure;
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

    @Transactional
    public boolean releaseForOfferExpiry(String reservationId) {
        if (reservationId == null || reservationId.isBlank()) {
            return false;
        }
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (reservation == null || "CONFIRMED".equals(reservation.getStatus())) {
            return false;
        }
        if (!"RESERVED".equals(reservation.getStatus())) {
            return "EXPIRED".equals(reservation.getStatus()) || "CANCELLED".equals(reservation.getStatus());
        }
        if (!releasePolicy.mayRelease(reservation)) {
            return false;
        }
        return releaseLocked(reservation, "EXPIRED");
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

    private boolean isActiveSeatConflict(DataIntegrityViolationException failure) {
        return failure.getCause() instanceof ConstraintViolationException violation
                && ACTIVE_SEAT_INDEX.equalsIgnoreCase(violation.getConstraintName());
    }

    private void releaseRedisUnlessHeld(String reservationId, String productId, int quantity,
                                        AtomicReference<HoldProgress> progress) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                HoldProgress reached = progress.get();
                if (reached == HoldProgress.SOLD_OUT
                        || (reached == HoldProgress.HELD && status != STATUS_ROLLED_BACK)) {
                    return;
                }
                if (reached == HoldProgress.REDIS_UNKNOWN) {
                    // Redis 장애 중일 가능성이 크다. 이 스레드는 아직 DB 연결을 쥐고 있으므로 여기서 기다리지 않는다.
                    inventoryReleaseExecutor.execute(() -> releaseOrRecord(reservationId, productId, quantity,
                            () -> resourceReservationService.releaseUncertainResource(
                                    inventoryKey(productId), quantity, reservationId)));
                } else {
                    releaseOrRecord(reservationId, productId, quantity,
                            () -> resourceReservationService.releaseResource(
                                    inventoryKey(productId), quantity, reservationId));
                }
            }
        });
    }

    private void releaseOrRecord(String reservationId, String productId, int quantity, Runnable release) {
        try {
            release.run();
        } catch (RuntimeException failure) {
            log.error("Failed to release Redis hold after a failed reservation: reservationId={}, productId={}, quantity={}",
                    reservationId, productId, quantity, failure);
            inventorySyncIssueService.record(reservationId, productId, quantity,
                    "ROLLBACK_RELEASE_REQUIRED", failure);
        }
    }

    /** 선점이 어디까지 진행됐는지. 실패했을 때 Redis 수량을 돌려줘야 하는지는 이 값으로 정한다. */
    private enum HoldProgress {
        /** Redis 응답을 받지 못했다. 선점이 실행됐을 수도, 나중에 실행될 수도 있다. */
        REDIS_UNKNOWN,
        /** 재고가 부족해 Redis 수량이 줄지 않았다. */
        SOLD_OUT,
        /** Redis 수량은 줄었고 DB에는 아직 반영하지 못했다. */
        REDIS_RESERVED,
        /** DB에도 기록했다. 트랜잭션이 롤백되면 돌려줘야 한다. */
        HELD
    }

    private String inventoryKey(String productId) {
        return "inventory:" + productId;
    }

    public static class SeatAlreadyReservedException extends RuntimeException {
        public SeatAlreadyReservedException(String seatId, Throwable cause) {
            super("SEAT_ALREADY_RESERVED: seatId=" + seatId, cause);
        }
    }

    public static class InsufficientInventoryException extends RuntimeException {
        public InsufficientInventoryException(String productId, int quantity) {
            super("INSUFFICIENT_STOCK: productId=" + productId + ", quantity=" + quantity);
        }
    }
}
