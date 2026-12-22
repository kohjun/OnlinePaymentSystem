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

    @Transactional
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

        try {
            Inventory inventory = inventoryRepository.findByIdForUpdate(productId)
                    .orElseThrow(() -> new IllegalStateException("Inventory not found: " + productId));
            if (inventory.getAvailableQuantity() < quantity) {
                throw new InsufficientInventoryException(productId, quantity);
            }
            inventory.setAvailableQuantity(inventory.getAvailableQuantity() - quantity);
            inventory.setReservedQuantity(inventory.getReservedQuantity() + quantity);
            inventoryRepository.saveAndFlush(inventory);

            return reservationRepository.saveAndFlush(newReservation(reservationId, productId, customerId,
                    quantity, expiresAt, origin, sourceType, sourceId));
        } catch (RuntimeException failure) {
            inventorySyncIssueService.record(reservationId, productId, quantity,
                    "HOLD_DB_APPLY_REQUIRED", failure);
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
        InventoryReservationRecord reservation = lockExpirableOffer(reservationId);
        if (reservation == null) {
            return false;
        }
        return !"RESERVED".equals(reservation.getStatus()) || releaseLocked(reservation, "EXPIRED");
    }

    /**
     * 기한이 지난 제안의 선점을 같은 수량 그대로 다음 순위 고객에게 넘긴다.
     *
     * 풀었다가 다시 잡으면 Redis 재고는 커밋 뒤에야 돌아오므로 같은 트랜잭션의 hold가 품절로 본다.
     * 그래서 DB와 Redis 수량은 그대로 두고 선점의 주인만 바꾼다.
     */
    @Transactional
    public OfferHandover handOverExpiredOffer(String expiredReservationId, String reservationId,
                                              String customerId, LocalDateTime expiresAt, String sourceId) {
        InventoryReservationRecord expired = lockExpirableOffer(expiredReservationId);
        if (expired == null) {
            return OfferHandover.BLOCKED;
        }
        if (!"RESERVED".equals(expired.getStatus())) {
            return holdReleasedOffer(expired, reservationId, customerId, expiresAt, sourceId);
        }

        expired.setStatus("EXPIRED");
        reservationRepository.saveAndFlush(expired);
        reservationRepository.saveAndFlush(newReservation(reservationId, expired.getProductId(), customerId,
                expired.getQuantity(), expiresAt, expired.getOrigin(), expired.getSourceType(), sourceId));
        closeUnusedReservationAfterHandover(expiredReservationId, reservationId);
        resourceReservationService.openHandover(inventoryKey(expired.getProductId()), expired.getQuantity(),
                Duration.between(LocalDateTime.now(), expiresAt), expiredReservationId, reservationId);
        return OfferHandover.HANDED_OVER;
    }

    /**
     * 당첨자가 결제창을 닫는 등으로 기한 전에 이미 풀린 선점은 재고를 새로 잡는다.
     * 그 사이 다른 곳에 팔렸으면 예외 대신 결과로 알려, 호출자가 만료를 커밋할 수 있게 한다.
     */
    private OfferHandover holdReleasedOffer(InventoryReservationRecord released, String reservationId,
                                            String customerId, LocalDateTime expiresAt, String sourceId) {
        String productId = released.getProductId();
        int quantity = released.getQuantity();
        try {
            // DB 반환은 이미 커밋됐다. Redis 반환이 늦어지는 중이면 품절로 보이므로 먼저 마친다(멱등).
            resourceReservationService.releaseResource(inventoryKey(productId), quantity, released.getReservationId());
        } catch (RuntimeException failure) {
            log.warn("Redis release still pending before offer handover: reservationId={}",
                    released.getReservationId());
        }
        // hold가 Redis를 잡은 뒤 DB에서 실패하면 롤백으로만 되돌릴 수 있으므로 DB 재고를 먼저 잠그고 본다.
        Inventory inventory = inventoryRepository.findByIdForUpdate(productId).orElseThrow();
        if (inventory.getAvailableQuantity() < quantity) {
            return OfferHandover.SOLD_OUT;
        }
        try {
            // 같은 클래스 안의 호출이라 예외를 잡아도 트랜잭션이 롤백 전용으로 표시되지 않는다.
            hold(reservationId, productId, customerId, quantity, expiresAt,
                    released.getOrigin(), released.getSourceType(), sourceId);
            return OfferHandover.HANDED_OVER;
        } catch (InsufficientInventoryException soldElsewhere) {
            return OfferHandover.SOLD_OUT;
        }
    }

    private InventoryReservationRecord lockExpirableOffer(String reservationId) {
        if (reservationId == null || reservationId.isBlank()) {
            return null;
        }
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (reservation == null) {
            return null;
        }
        boolean expirable = switch (reservation.getStatus()) {
            case "RESERVED" -> releasePolicy.mayRelease(reservation);
            case "EXPIRED", "CANCELLED" -> true;
            default -> false;
        };
        return expirable ? reservation : null;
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
                if (status != STATUS_ROLLED_BACK) {
                    return;
                }
                try {
                    resourceReservationService.releaseResource(inventoryKey(productId), quantity, reservationId);
                } catch (RuntimeException failure) {
                    log.error("Failed to release Redis hold after transaction rollback: reservationId={}",
                            reservationId, failure);
                    inventorySyncIssueService.record(reservationId, productId, quantity,
                            "ROLLBACK_RELEASE_REQUIRED", failure);
                }
            }
        });
    }

    private void closeUnusedReservationAfterHandover(String expiredReservationId, String reservationId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_UNKNOWN) {
                    return;
                }
                String unused = status == STATUS_COMMITTED ? expiredReservationId : reservationId;
                try {
                    resourceReservationService.closeHandover(unused);
                } catch (RuntimeException failure) {
                    // 수량과 무관한 기록이라 남아 있어도 재고는 맞는다.
                    log.warn("Unused Redis reservation left open after handover: reservationId={}", unused, failure);
                }
            }
        });
    }

    private String inventoryKey(String productId) {
        return "inventory:" + productId;
    }

    public enum OfferHandover {
        /** 다음 순위 고객이 재고를 선점했다. */
        HANDED_OVER,
        /** 기한 전에 풀린 재고가 다른 곳에 팔려 넘길 수량이 없다. 만료는 그대로 진행한다. */
        SOLD_OUT,
        /** 결제가 진행 중이거나 끝나 제안을 만료시킬 수 없다. */
        BLOCKED
    }

    public static class InsufficientInventoryException extends RuntimeException {
        public InsufficientInventoryException(String productId, int quantity) {
            super("INSUFFICIENT_STOCK: productId=" + productId + ", quantity=" + quantity);
        }
    }
}
