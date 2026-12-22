package com.example.payment.application.service;

import com.example.payment.domain.entity.*;
import com.example.payment.domain.model.marketplace.MarketplaceOrder;
import com.example.payment.domain.repository.*;
import com.example.payment.infrastructure.util.ResourceReservationService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.LocalDateTime;
import java.util.UUID;

@Service @RequiredArgsConstructor
public class InventoryRestorationService {
    private final InventoryMovementRepository movementRepository;
    private final InventoryRepository inventoryRepository;
    private final InventoryReservationRecordRepository reservationRepository;
    private final ResourceReservationService resourceReservationService;
    private final InventorySyncIssueRepository syncIssues;

    @Transactional
    public InventoryMovement restoreCancelledOrder(MarketplaceOrder order, String operationKey) {
        InventoryReservationRecord reservation = order.getReservationId() == null ? null
                : reservationRepository.findByIdForUpdate(order.getReservationId()).orElse(null);
        var inventory = inventoryRepository.findByIdForUpdate(order.getProductId()).orElseThrow();
        var existing = movementRepository.findByOperationKey(operationKey).orElse(null);
        if (existing != null) return existing;
        if (reservation != null && "RELEASED".equals(reservation.getStatus())) {
            throw new IllegalStateException("Inventory was already restored with another operation");
        }
        inventory.setAvailableQuantity(inventory.getAvailableQuantity() + order.getQuantity());
        if (inventory.getAvailableQuantity() > inventory.getTotalQuantity()) throw new IllegalStateException("Inventory restoration exceeds total stock");
        inventoryRepository.save(inventory);
        if (reservation != null) {
            reservation.setStatus("RELEASED");
            reservationRepository.save(reservation);
        }
        var movement = movementRepository.saveAndFlush(InventoryMovement.builder().movementId("INVMOV-" + UUID.randomUUID())
                .operationKey(operationKey).marketplaceOrderId(order.getMarketplaceOrderId())
                .reservationId(order.getReservationId()).productId(order.getProductId()).quantity(order.getQuantity())
                .type("ORDER_CANCELLATION_RESTORE").status("APPLIED").createdAt(LocalDateTime.now()).build());
        projectToRedis(order.getProductId(), order.getQuantity(), operationKey);
        return movement;
    }

    /** 마켓플레이스 주문 없이 확정된 재고를 돌려놓는다. 예약 상태가 RELEASED로 바뀌므로 두 번 부르면 아무것도 하지 않는다. */
    @Transactional
    public void restoreConfirmedReservation(String reservationId, String operationKey) {
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (reservation == null || !"CONFIRMED".equals(reservation.getStatus())) return;
        var inventory = inventoryRepository.findByIdForUpdate(reservation.getProductId()).orElseThrow();
        inventory.setAvailableQuantity(inventory.getAvailableQuantity() + reservation.getQuantity());
        if (inventory.getAvailableQuantity() > inventory.getTotalQuantity()) throw new IllegalStateException("Inventory restoration exceeds total stock");
        inventoryRepository.save(inventory);
        reservation.setStatus("RELEASED");
        reservationRepository.save(reservation);
        projectToRedis(reservation.getProductId(), reservation.getQuantity(), operationKey);
    }

    private void projectToRedis(String productId, int quantity, String operationKey) {
        syncIssues.save(InventorySyncIssue.builder().issueId("RESTORE-" + UUID.randomUUID())
                .reservationId(operationKey).productId(productId).quantity(quantity)
                .issueType("RESTORE_REDIS_REQUIRED").status("PENDING").attemptCount(0).build());
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    try { resourceReservationService.restoreConfirmedResource("inventory:" + productId, quantity, operationKey); }
                    catch (RuntimeException ignored) { /* The durable projection remains pending. */ }
                }
            });
        }
    }
}
