package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryManagementService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.application.service.ReservationOrchestrator;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.ReservationResponse;
import com.example.payment.scheduler.InventoryReconciliationJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** 단독 예약 API의 선점, 확정, 취소, 만료가 Redis와 DB 재고를 같은 수량으로 유지하는지 확인한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = "spring.data.redis.timeout=500")
class StandaloneReservationLedgerIntegrationTest extends TestcontainersIntegrationSupport {

    private static final int STOCK = 10;
    private static final String CUSTOMER = "CUS-STANDALONE";

    @Autowired private ReservationOrchestrator orchestrator;
    @Autowired private InventoryManagementService inventoryManagement;
    @Autowired private ResourceReservationService redis;
    @Autowired private InventoryRepository inventories;
    @Autowired private InventoryReservationRecordRepository reservations;
    @Autowired private InventorySyncIssueRepository issues;
    @Autowired private InventorySyncIssueService issueService;
    @Autowired private InventoryHoldService holds;
    @Autowired private InventoryReleasePolicy releasePolicy;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RedisTemplate<String, Object> redisTemplate;
    @Autowired private JdbcTemplate jdbc;

    private final String productId = "STANDALONE-" + UUID.randomUUID();
    private final String key = "inventory:" + productId;

    @BeforeEach
    void setUp() {
        jdbc.update("insert into products (id, name, description, price, category, created_at, updated_at) "
                + "values (?, 'Standalone', 'Standalone', 100.00, 'TEST', now(), now())", productId);
        inventories.saveAndFlush(Inventory.builder().productId(productId)
                .totalQuantity(STOCK).availableQuantity(STOCK).reservedQuantity(0).build());
        redis.initializeResource(key, STOCK, STOCK);
    }

    @Test
    void expiredReservationReturnsItsStockOnce() {
        String reservationId = reserve(2);
        assertStock(STOCK - 2, 2);

        expireReservations();
        assertStock(STOCK - 2, 2);
        jdbc.update("update inventory_reservations set expires_at = ? where reservation_id = ?",
                LocalDateTime.now().minusSeconds(1), reservationId);
        expireReservations();
        expireReservations();

        assertStock(STOCK, 0);
        assertEquals("CANCELLED", status(reservationId));
    }

    @Test
    void expiryLeavesAnotherLiveHoldOfTheSameProductAlone() {
        String live = "RES-LIVE-" + UUID.randomUUID();
        holds.hold(live, productId, "CUS-LIVE", 3, LocalDateTime.now().plusMinutes(5), "CHECKOUT", null, null);
        String expired = reserve(2);
        assertStock(STOCK - 5, 5);

        jdbc.update("update inventory_reservations set expires_at = ? where reservation_id = ?",
                LocalDateTime.now().minusSeconds(1), expired);
        expireReservations();

        assertStock(STOCK - 3, 3);
        assertEquals("RESERVED", status(live));
        assertEquals("CANCELLED", status(expired));
    }

    @Test
    void cancelledReservationReturnsItsStockOnce() {
        String reservationId = reserve(2);

        assertTrue(orchestrator.cancelCompleteReservation(reservationId, CUSTOMER, "test"));
        assertFalse(orchestrator.cancelCompleteReservation(reservationId, CUSTOMER, "test"));
        assertFalse(holds.releaseStandaloneHold(reservationId));

        assertStock(STOCK, 0);
        assertEquals("CANCELLED", status(reservationId));
    }

    @Test
    void confirmedReservationLeavesTheHoldAndRollbackReturnsIt() {
        String reservationId = reserve(2);

        assertTrue(inventoryManagement.confirmReservation("TX", reservationId, "ORD-1", "PAY-1").isSuccess());
        assertStock(STOCK - 2, 0);
        assertEquals("CONFIRMED", status(reservationId));

        assertTrue(inventoryManagement.rollbackReservation("TX", reservationId, "ORD-1", "test"));
        assertStock(STOCK, 0);
        assertEquals("CANCELLED", status(reservationId));
    }

    @Test
    void failedOrderReturnsTheStockOfTheCompleteFlow() {
        assertEquals("FAILED", orchestrator.processCompleteReservation(CompleteReservationRequest.builder()
                .idempotencyKey(UUID.randomUUID().toString()).correlationId(UUID.randomUUID().toString())
                .productId(productId).customerId(CUSTOMER).quantity(1).clientId("FAIL_ORDER")
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(new BigDecimal("100.00")).currency("KRW").paymentMethod("CREDIT_CARD").build())
                .build()).getStatus());

        assertStock(STOCK, 0);
    }

    @Test
    void reservationIsSoldOutWhenTheDatabaseHasNoStock() {
        jdbc.update("update inventory set available_quantity = 1 where product_id = ?", productId);

        ReservationResponse response = orchestrator.createInventoryReservationOnly(productId, CUSTOMER, 2, "test");

        assertEquals("INSUFFICIENT_INVENTORY", response.getErrorCode());
        assertRedis(STOCK, 0);
        assertDatabase(1, 0);
        assertTrue(reservations.findByProductId(productId).isEmpty());
    }

    @Test
    void cancellingAReservationThatNeverReducedTheDatabaseReturnsOnlyRedis() {
        String reservationId = "RES-OLD-" + UUID.randomUUID();
        redis.reserveResource(key, 2, Duration.ofMinutes(5), reservationId);
        reservations.saveAndFlush(InventoryReservationRecord.builder().reservationId(reservationId)
                .productId(productId).customerId(CUSTOMER).quantity(2).status("RESERVED")
                .expiresAt(LocalDateTime.now().plusMinutes(5)).createdAt(LocalDateTime.now()).build());

        assertTrue(orchestrator.cancelCompleteReservation(reservationId, CUSTOMER, "test"));

        assertStock(STOCK, 0);
        assertEquals("CANCELLED", status(reservationId));
    }

    private String reserve(int quantity) {
        ReservationResponse response = orchestrator.createInventoryReservationOnly(productId, CUSTOMER, quantity, "test");
        assertEquals("SUCCESS", response.getStatus());
        return response.getReservationId();
    }

    /** 만료 정리를 실제 작업으로 돌리되, 공유 DB에 남은 다른 테스트의 예약은 건드리지 않도록 이 상품만 조회되게 한다. */
    private void expireReservations() {
        InventoryReservationRecordRepository thisProduct =
                mock(InventoryReservationRecordRepository.class, delegatesTo(reservations));
        doAnswer(invocation -> {
            List<InventoryReservationRecord> expired = reservations.findByStatusAndExpiresAtBefore(
                    invocation.getArgument(0), invocation.getArgument(1));
            return expired.stream().filter(reservation -> productId.equals(reservation.getProductId())).toList();
        }).when(thisProduct).findByStatusAndExpiresAtBefore(any(), any());
        ReflectionTestUtils.invokeMethod(new InventoryReconciliationJob(inventories, redis, thisProduct,
                transactionManager, redisTemplate, issues, issueService, holds, releasePolicy),
                "cleanupExpiredReservations");
    }

    private String status(String reservationId) {
        return reservations.findById(reservationId).orElseThrow().getStatus();
    }

    private void assertStock(int available, int reserved) {
        assertRedis(available, reserved);
        assertDatabase(available, reserved);
    }

    private void assertRedis(int available, int reserved) {
        Map<String, Object> status = redis.getResourceStatus(key);
        assertEquals(available, Integer.parseInt(String.valueOf(status.get("available"))), "redis available");
        assertEquals(reserved, Integer.parseInt(String.valueOf(status.get("reserved"))), "redis reserved");
    }

    private void assertDatabase(int available, int reserved) {
        Inventory inventory = inventories.findById(productId).orElseThrow();
        assertEquals(available, inventory.getAvailableQuantity(), "database available");
        assertEquals(reserved, inventory.getReservedQuantity(), "database reserved");
    }
}
