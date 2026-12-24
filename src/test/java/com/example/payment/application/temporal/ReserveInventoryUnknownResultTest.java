package com.example.payment.application.temporal;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.application.service.PaymentObservationWriter;
import com.example.payment.application.service.RefundCoordinator;
import com.example.payment.application.service.RefundLedgerWriter;
import com.example.payment.application.service.ReservationAuthorizationFence;
import com.example.payment.application.service.booking.BookingPaymentWriter;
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
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.TransientDataAccessResourceException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Redis 선점 결과를 모를 때, 재시도하는 동안에는 Redis를 풀지 않고 보상 단계에서 한 번만 되돌린다.
 */
@ExtendWith(MockitoExtension.class)
class ReserveInventoryUnknownResultTest {

    private static final String KEY = "inventory:PROD-001";
    private static final String TASK_QUEUE = "unknown-reserve";

    @Mock private ResourceReservationService redis;
    @Mock private InventoryRepository inventories;
    @Mock private InventoryReservationRecordRepository reservations;
    @Mock private InventorySyncIssueRepository syncIssues;
    @Mock private InventorySyncIssueService issueService;
    @Mock private InventoryReleasePolicy releasePolicy;
    @Mock private ReservationAuthorizationFence authorizationFence;
    @InjectMocks private InventoryHoldService holds;
    private CompleteReservationActivitiesImpl activities;

    @BeforeEach
    void setUp() {
        activities = new CompleteReservationActivitiesImpl(redis, inventories, reservations,
                mock(OrderRecordRepository.class), mock(PaymentRecordRepository.class),
                mock(PaymentGatewayFactory.class), mock(OutboxEventService.class), issueService,
                mock(RefundCoordinator.class), mock(PaymentObservationWriter.class), releasePolicy,
                mock(RefundLedgerWriter.class), holds, mock(BookingPaymentWriter.class));
    }

    @Test
    void releasesOnceAfterEveryAttemptTimedOut() {
        when(redis.reserveResource(eq(KEY), eq(1), any(), anyString())).thenThrow(timeout());

        assertEquals("FAILED", runWorkflow().getStatus());

        InOrder order = inOrder(redis);
        order.verify(redis, times(3)).reserveResource(eq(KEY), eq(1), any(), anyString());
        order.verify(redis).releaseUncertainResource(eq(KEY), eq(1), anyString());
        order.verifyNoMoreInteractions();
        verifyNoInteractions(syncIssues, issueService);
    }

    @Test
    void recordsTheReleaseWhenRedisIsStillUnavailableDuringCompensation() {
        when(redis.reserveResource(eq(KEY), eq(1), any(), anyString())).thenThrow(timeout());
        when(redis.releaseUncertainResource(eq(KEY), eq(1), anyString())).thenThrow(timeout());

        assertEquals("FAILED", runWorkflow().getStatus());

        ArgumentCaptor<InventorySyncIssue> recorded = ArgumentCaptor.forClass(InventorySyncIssue.class);
        verify(syncIssues).save(recorded.capture());
        assertEquals("ROLLBACK_RELEASE_REQUIRED", recorded.getValue().getIssueType());
        assertEquals("PENDING", recorded.getValue().getStatus());
        assertEquals("PROD-001", recorded.getValue().getProductId());
        assertEquals(1, recorded.getValue().getQuantity());
        // 보상 트랜잭션 안에서 DB 연결을 하나 더 쓰지 않는다.
        verifyNoInteractions(issueService);
    }

    @Test
    void retriesCompensationWhenTheReleaseCannotBeRecorded() {
        when(redis.reserveResource(eq(KEY), eq(1), any(), anyString())).thenThrow(timeout());
        when(redis.releaseUncertainResource(eq(KEY), eq(1), anyString())).thenThrow(timeout()).thenReturn(true);
        when(syncIssues.save(any())).thenThrow(new TransientDataAccessResourceException("database unavailable"));

        assertEquals("FAILED", runWorkflow().getStatus());

        verify(redis, times(2)).releaseUncertainResource(eq(KEY), eq(1), anyString());
    }

    @Test
    void closesTheEarlierAttemptWhenARetryFindsNoStock() {
        // 시간 초과된 첫 스크립트는 재고가 돌아온 뒤에 실행될 수 있고, 워크플로는 실패 반환 뒤 보상하지 않는다.
        when(redis.reserveResource(eq(KEY), eq(1), any(), anyString())).thenThrow(timeout()).thenReturn(false);

        CompleteReservationResponse response = runWorkflow();

        assertEquals("FAILED", response.getStatus());
        assertTrue(response.getMessage().contains("재고가 부족합니다"), response.getMessage());
        verify(redis, times(2)).reserveResource(eq(KEY), eq(1), any(), anyString());
        verify(redis).releaseUncertainResource(eq(KEY), eq(1), anyString());
    }

    @Test
    void leavesNoMarkerWhenTheFirstAttemptFindsNoStock() {
        when(redis.reserveResource(eq(KEY), eq(1), any(), anyString())).thenReturn(false);

        assertEquals("FAILED", runWorkflow().getStatus());

        verify(redis, never()).releaseUncertainResource(anyString(), anyInt(), anyString());
    }

    @Test
    void databaseFailureKeepsTheRedisHoldForTheNextAttempt() {
        ReservationWorkflowCommand command = ReservationWorkflowCommand.from(
                "WF-1", "RES-1", "ORD-1", "PAY-1", WorkflowHistoryFixtures.request());
        when(redis.reserveResource(eq(KEY), eq(1), any(), eq("RES-1"))).thenReturn(true);
        when(inventories.findByIdForUpdate("PROD-001")).thenReturn(Optional.of(Inventory.builder()
                .productId("PROD-001").totalQuantity(10).availableQuantity(10).reservedQuantity(0).build()));
        doThrow(new TransientDataAccessResourceException("connection reset"))
                .doAnswer(call -> call.getArgument(0))
                .when(reservations).saveAndFlush(any());

        assertThrows(TransientDataAccessResourceException.class, () -> activities.reserveInventory(command));
        assertTrue(activities.reserveInventory(command).isSuccess());

        verify(redis, never()).releaseResource(anyString(), anyInt(), anyString());
        verify(redis, never()).releaseUncertainResource(anyString(), anyInt(), anyString());
        verifyNoInteractions(syncIssues, issueService);
    }

    @Test
    void compensationWithoutDatabaseRowDoesNotReportACancelledReservation() {
        ReservationWorkflowCommand command = ReservationWorkflowCommand.from(
                "WF-1", "RES-1", "ORD-1", "PAY-1", WorkflowHistoryFixtures.request());

        assertFalse(holds.compensate(command));

        verify(redis).releaseUncertainResource(KEY, 1, "RES-1");
    }

    private CompleteReservationResponse runWorkflow() {
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            Worker worker = environment.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
            environment.start();
            return environment.getWorkflowClient().newWorkflowStub(CompleteReservationWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("unknown-reserve").build())
                    .process(WorkflowHistoryFixtures.request());
        }
    }

    private static ResourceReservationInfrastructureException timeout() {
        return new ResourceReservationInfrastructureException("Redis command timed out");
    }
}
