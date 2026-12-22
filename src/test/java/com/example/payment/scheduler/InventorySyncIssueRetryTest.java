package com.example.payment.scheduler;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationRejectedException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.infrastructure.util.ResourceReservationUnreachableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 동기화 작업을 언제 포기하고 언제 계속 재시도하는지 검증한다. */
class InventorySyncIssueRetryTest {

    private static final int GIVE_UP_AFTER = 20;

    private final ResourceReservationService resources = mock(ResourceReservationService.class);
    private final InventoryReservationRecordRepository reservations = mock(InventoryReservationRecordRepository.class);
    private final InventorySyncIssueRepository issues = mock(InventorySyncIssueRepository.class);
    private final InventoryHoldService holds = mock(InventoryHoldService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    @SuppressWarnings("unchecked")
    private final InventoryReconciliationJob job = new InventoryReconciliationJob(mock(InventoryRepository.class),
            resources, reservations, transactions, mock(RedisTemplate.class), issues,
            mock(InventorySyncIssueService.class), holds, mock(InventoryReleasePolicy.class));

    @ParameterizedTest
    @ValueSource(strings = {"RELEASE_REDIS_REQUIRED", "RESTORE_REDIS_REQUIRED",
            "ROLLBACK_RELEASE_REQUIRED", "RESERVE_RELEASE_REQUIRED"})
    void returnIsNeverAbandonedWhileRedisIsUnreachable(String type) {
        InventorySyncIssue issue = pendingRedisIssues(type).get(0);
        redisFailsWith(new ResourceReservationUnreachableException("release failed",
                new IllegalStateException("Currently not connected. Commands are rejected.")));

        runPasses(GIVE_UP_AFTER * 3);

        assertEquals("PENDING", issue.getStatus());
        assertEquals(0, issue.getAttemptCount());
        assertTrue(issue.getFailureReason().contains("Currently not connected"), issue.getFailureReason());

        redisRecovers();
        runPasses(1);
        assertEquals("RESOLVED", issue.getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RELEASE_REDIS_REQUIRED", "RESTORE_REDIS_REQUIRED",
            "ROLLBACK_RELEASE_REQUIRED", "RESERVE_RELEASE_REQUIRED"})
    void definiteScriptErrorIsLeftForTheOperator(String type) {
        InventorySyncIssue issue = pendingRedisIssues(type).get(0);
        redisFailsWith(new ResourceReservationRejectedException("code=INVALID_RESERVATION_STATUS"));

        runPasses(GIVE_UP_AFTER - 1);
        assertEquals("PENDING", issue.getStatus());

        runPasses(1);
        assertEquals("FAILED", issue.getStatus());
        assertEquals("code=INVALID_RESERVATION_STATUS", issue.getFailureReason());
    }

    @Test
    void outageDoesNotUseUpTheAttemptsOfADefiniteError() {
        InventorySyncIssue issue = pendingRedisIssues("RELEASE_REDIS_REQUIRED").get(0);
        issue.setAttemptCount(GIVE_UP_AFTER - 1);

        redisFailsWith(new ResourceReservationUnreachableException("release failed", null));
        runPasses(5);
        assertEquals("PENDING", issue.getStatus());

        redisFailsWith(new ResourceReservationRejectedException("code=RESERVATION_NOT_FOUND"));
        runPasses(1);
        assertEquals("FAILED", issue.getStatus());
    }

    @Test
    void errorReplyFromRedisKeepsRetryingWithoutHoldingUpOtherReturns() {
        // LOADING이나 WRONGTYPE처럼 Redis는 답했지만 스크립트 결과는 없는 경우다.
        List<InventorySyncIssue> pending = pendingRedisIssues("RELEASE_REDIS_REQUIRED", "RELEASE_REDIS_REQUIRED");
        doThrow(new ResourceReservationInfrastructureException("LOADING")).when(resources)
                .releaseResource(anyString(), anyInt(), eq(pending.get(0).getReservationId()));

        runPasses(GIVE_UP_AFTER + 1);

        assertEquals("PENDING", pending.get(0).getStatus());
        assertEquals("RESOLVED", pending.get(1).getStatus());
    }

    @Test
    void unreachableRedisStopsTheRemainingReturnsButNotDatabaseRepairs() {
        List<InventorySyncIssue> pending = pendingRedisIssues("RELEASE_REDIS_REQUIRED", "RELEASE_REDIS_REQUIRED");
        InventorySyncIssue repair = issue("DB-1", "RELEASE_DB_APPLY_REQUIRED");
        when(issues.findByStatusAndIssueTypeNotInOrderByUpdatedAtAsc(eq("PENDING"), any(), any()))
                .thenReturn(List.of(repair));
        when(reservations.findByIdForUpdate("HOLD-DB-1"))
                .thenReturn(Optional.of(InventoryReservationRecord.builder().build()));
        redisFailsWith(new ResourceReservationUnreachableException("release failed", null));

        runPasses(1);

        // 답이 없는 Redis를 행마다 기다리면 스케줄러 스레드가 제한 시간만큼 거듭 묶인다.
        verify(resources, times(1)).releaseResource(anyString(), anyInt(), anyString());
        verify(resources, never()).releaseResource(anyString(), anyInt(), eq(pending.get(1).getReservationId()));
        assertEquals("RESOLVED", repair.getStatus());
    }

    @Test
    void databaseRepairStillGivesUpAfterTheLimit() {
        InventorySyncIssue repair = issue("DB-2", "ORDER_CANCELLATION_RESTORE_REQUIRED");
        when(issues.findByStatusAndIssueTypeNotInOrderByUpdatedAtAsc(eq("PENDING"), any(), any()))
                .thenReturn(List.of(repair));

        runPasses(GIVE_UP_AFTER);

        assertEquals("FAILED", repair.getStatus());
    }

    private List<InventorySyncIssue> pendingRedisIssues(String... types) {
        List<InventorySyncIssue> pending = java.util.stream.IntStream.range(0, types.length)
                .mapToObj(i -> issue("REDIS-" + i, types[i])).toList();
        when(issues.findByStatusAndIssueTypeInOrderByUpdatedAtAsc(eq("PENDING"), any(), any()))
                .thenAnswer(call -> pending.stream().filter(issue -> "PENDING".equals(issue.getStatus())).toList());
        return pending;
    }

    private InventorySyncIssue issue(String id, String type) {
        InventorySyncIssue issue = InventorySyncIssue.builder().issueId(id).reservationId("HOLD-" + id)
                .productId("PROD-001").quantity(1).issueType(type).status("PENDING").attemptCount(0).build();
        when(issues.findById(id)).thenReturn(Optional.of(issue));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return issue;
    }

    private void redisFailsWith(RuntimeException failure) {
        doThrow(failure).when(resources).releaseResource(anyString(), anyInt(), anyString());
        doThrow(failure).when(resources).releaseUncertainResource(anyString(), anyInt(), anyString());
        doThrow(failure).when(resources).restoreConfirmedResource(anyString(), anyInt(), anyString());
    }

    private void redisRecovers() {
        doReturn(true).when(resources).releaseResource(anyString(), anyInt(), anyString());
        doReturn(true).when(resources).releaseUncertainResource(anyString(), anyInt(), anyString());
        doReturn(true).when(resources).restoreConfirmedResource(anyString(), anyInt(), anyString());
    }

    private void runPasses(int passes) {
        for (int pass = 0; pass < passes; pass++) {
            job.reconcileInventoryCounters();
        }
    }
}
