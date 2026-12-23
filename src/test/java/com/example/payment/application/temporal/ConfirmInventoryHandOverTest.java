package com.example.payment.application.temporal;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.application.service.PaymentObservationWriter;
import com.example.payment.application.service.RefundCoordinator;
import com.example.payment.application.service.RefundLedgerWriter;
import com.example.payment.application.service.booking.BookingPaymentWriter;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.infrastructure.util.ResourceReservationUnreachableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 재조정 작업이 넘겨받은 재고를 Redis에 반영하기 전에 다음 순위가 결제를 마친 경우를 검증한다. */
@ExtendWith(MockitoExtension.class)
class ConfirmInventoryHandOverTest {

    private static final String KEY = "inventory:PROD-001";

    @Mock private ResourceReservationService redis;
    @Mock private InventoryRepository inventories;
    @Mock private InventoryReservationRecordRepository reservations;
    @Mock private InventorySyncIssueRepository syncIssues;
    @Mock private InventorySyncIssueService issueService;
    @InjectMocks private InventoryHoldService holds;
    private CompleteReservationActivitiesImpl activities;

    private final ReservationWorkflowCommand command = ReservationWorkflowCommand.from(
            "WF-1", "RES-NEXT", "ORD-1", "PAY-1", WorkflowHistoryFixtures.request());
    private final Inventory inventory = Inventory.builder()
            .productId("PROD-001").totalQuantity(1).availableQuantity(0).reservedQuantity(1).build();

    @BeforeEach
    void setUp() {
        activities = new CompleteReservationActivitiesImpl(redis, inventories, reservations,
                mock(OrderRecordRepository.class), mock(PaymentRecordRepository.class),
                mock(PaymentGatewayFactory.class), mock(OutboxEventService.class), issueService,
                mock(RefundCoordinator.class), mock(PaymentObservationWriter.class),
                mock(InventoryReleasePolicy.class), mock(RefundLedgerWriter.class), holds,
                mock(BookingPaymentWriter.class));
    }

    @Test
    void pendingHandOverIsAppliedBeforeConfirming() {
        InventoryReservationRecord successor = reservation("AUCTION_WINNER");
        pendingHandOver();
        when(inventories.findByIdForUpdate("PROD-001")).thenReturn(Optional.of(inventory));
        when(redis.confirmResource(KEY, 1, "RES-NEXT")).thenReturn(true);

        assertTrue(activities.confirmInventory(command).isSuccess());

        InOrder calls = inOrder(redis);
        calls.verify(redis).handOverResource(KEY, 1, "RES-EXPIRED", "RES-NEXT");
        calls.verify(redis).confirmResource(KEY, 1, "RES-NEXT");
        assertEquals("CONFIRMED", successor.getStatus());
        assertEquals(0, inventory.getReservedQuantity());
    }

    @Test
    void unreachableRedisFailsTheActivityWithoutConfirming() {
        InventoryReservationRecord successor = reservation("RAFFLE_WINNER");
        pendingHandOver();
        when(redis.handOverResource(KEY, 1, "RES-EXPIRED", "RES-NEXT"))
                .thenThrow(new ResourceReservationUnreachableException("hand-over failed", null));

        // 실패 결과를 돌려주면 워크플로가 재시도하지 않고 바로 환불하므로 예외로 끝나야 한다.
        assertThrows(ResourceReservationInfrastructureException.class, () -> activities.confirmInventory(command));

        verify(redis, never()).confirmResource(anyString(), anyInt(), anyString());
        assertEquals("RESERVED", successor.getStatus());
        verifyNoInteractions(inventories, issueService);
    }

    @Test
    void directCheckoutConfirmsWithoutLookingForAHandOver() {
        reservation("DIRECT_INTENT");
        when(inventories.findByIdForUpdate("PROD-001")).thenReturn(Optional.of(inventory));
        when(redis.confirmResource(KEY, 1, "RES-NEXT")).thenReturn(true);

        assertTrue(activities.confirmInventory(command).isSuccess());

        verifyNoInteractions(syncIssues);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXPIRED", "CANCELLED"})
    void reservationThatAlreadyGaveUpItsStockIsNotConfirmed(String status) {
        InventoryReservationRecord expired = reservation("AUCTION_WINNER");
        expired.setStatus(status);

        assertFalse(activities.confirmInventory(command).isSuccess());

        assertEquals(status, expired.getStatus());
        verifyNoInteractions(redis, inventories, syncIssues, issueService);
    }

    private InventoryReservationRecord reservation(String origin) {
        InventoryReservationRecord reservation = InventoryReservationRecord.builder().reservationId("RES-NEXT")
                .productId("PROD-001").quantity(1).origin(origin).status("RESERVED").build();
        when(reservations.findByIdForUpdate("RES-NEXT")).thenReturn(Optional.of(reservation));
        return reservation;
    }

    /** 앞 순위는 처음 선점한 예약이라 자기 인계 기록이 없다. */
    private void pendingHandOver() {
        when(syncIssues.findById(any())).thenReturn(Optional.of(InventorySyncIssue.builder()
                        .reservationId("RES-NEXT").replacedReservationId("RES-EXPIRED").productId("PROD-001")
                        .quantity(1).issueType("HAND_OVER_REDIS_REQUIRED").status("PENDING").build()))
                .thenReturn(Optional.empty());
    }
}
