package com.example.payment.scheduler;

import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.Test;

import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.application.service.InventorySyncIssueService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.data.redis.core.RedisTemplate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InventoryReconciliationJobTest {

    private final InventoryRepository inventoryRepository = mock(InventoryRepository.class);
    private final ResourceReservationService resourceReservationService = mock(ResourceReservationService.class);
    private final InventoryReservationRecordRepository inventoryReservationRecordRepository = mock(InventoryReservationRecordRepository.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
    private final InventorySyncIssueRepository inventorySyncIssueRepository = mock(InventorySyncIssueRepository.class);
    private final InventorySyncIssueService inventorySyncIssueService = mock(InventorySyncIssueService.class);
    private final com.example.payment.application.service.InventoryHoldService holds = mock(com.example.payment.application.service.InventoryHoldService.class);
    private final org.springframework.data.domain.Pageable firstPage = org.springframework.data.domain.PageRequest.of(
            0, InventoryReconciliationJob.MISMATCH_SCAN_PAGE_SIZE);
    private final InventoryReconciliationJob job = new InventoryReconciliationJob(
            inventoryRepository,
            resourceReservationService,
            inventoryReservationRecordRepository,
            transactionManager,
            redisTemplate,
            inventorySyncIssueRepository,
            inventorySyncIssueService,
            holds,
            mock(com.example.payment.application.service.InventoryReleasePolicy.class)
    );

    @Test
    void legacyReleaseRepairDelegatesToFencedReleaseWithoutWritingCountersAgain() {
        var issue = com.example.payment.domain.entity.InventorySyncIssue.builder()
                .issueId("ISSUE-1").reservationId("HOLD-1").productId("PROD-001")
                .quantity(1).issueType("RELEASE_DB_APPLY_REQUIRED").status("PENDING").build();
        when(inventorySyncIssueRepository.findById("ISSUE-1")).thenReturn(java.util.Optional.of(issue));
        when(inventoryReservationRecordRepository.findByIdForUpdate("HOLD-1"))
                .thenReturn(java.util.Optional.of(com.example.payment.domain.entity.InventoryReservationRecord.builder().build()));
        when(transactionManager.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        when(holds.compensate("HOLD-1")).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(job, "applyDatabaseRepair", issue);
        assertEquals("RESOLVED", issue.getStatus());
        org.mockito.Mockito.verify(holds).compensate("HOLD-1");
        org.mockito.Mockito.verifyNoInteractions(inventoryRepository, resourceReservationService);
    }

    @Test
    void legacyRepairDoesNotResolveAnUncertainPayment() {
        var issue = com.example.payment.domain.entity.InventorySyncIssue.builder()
                .issueId("ISSUE-2").reservationId("HOLD-2").issueType("RELEASE_DB_APPLY_REQUIRED")
                .status("PENDING").build();
        when(inventorySyncIssueRepository.findById("ISSUE-2")).thenReturn(java.util.Optional.of(issue));
        when(inventoryReservationRecordRepository.findByIdForUpdate("HOLD-2"))
                .thenReturn(java.util.Optional.of(com.example.payment.domain.entity.InventoryReservationRecord.builder().build()));
        when(transactionManager.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        when(holds.compensate("HOLD-2")).thenThrow(new IllegalStateException("Payment verification blocks release"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(job, "applyDatabaseRepair", issue));
        assertEquals("PENDING", issue.getStatus());
        org.mockito.Mockito.verify(inventorySyncIssueRepository, org.mockito.Mockito.never()).save(org.mockito.ArgumentMatchers.any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "RESERVE_RELEASE_REQUIRED,RESERVED", "RESERVE_RELEASE_REQUIRED,CONFIRMED",
            "ROLLBACK_RELEASE_REQUIRED,RESERVED", "ROLLBACK_RELEASE_REQUIRED,CONFIRMED"})
    void releaseRecordLeftByAFailedAttemptDoesNotCancelTheRetriedHold(String issueType, String status) {
        var issue = pendingIssue(issueType);
        when(inventoryReservationRecordRepository.findById("HOLD-1")).thenReturn(java.util.Optional.of(
                com.example.payment.domain.entity.InventoryReservationRecord.builder().status(status).build()));

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(job, "reconcileSyncIssues");

        assertEquals("RESOLVED", issue.getStatus());
        org.mockito.Mockito.verifyNoInteractions(resourceReservationService);
    }

    @Test
    void releaseRecordWithoutDatabaseReservationBlocksTheLateReserveScript() {
        var issue = pendingIssue("ROLLBACK_RELEASE_REQUIRED");

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(job, "reconcileSyncIssues");

        assertEquals("RESOLVED", issue.getStatus());
        org.mockito.Mockito.verify(resourceReservationService)
                .releaseUncertainResource("inventory:PROD-001", 1, "HOLD-1");
    }

    @Test
    void committedReleaseIsStillAppliedToRedis() {
        var issue = pendingIssue("RELEASE_REDIS_REQUIRED");
        when(inventoryReservationRecordRepository.findById("HOLD-1")).thenReturn(java.util.Optional.of(
                com.example.payment.domain.entity.InventoryReservationRecord.builder().status("CANCELLED").build()));

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(job, "reconcileSyncIssues");

        assertEquals("RESOLVED", issue.getStatus());
        org.mockito.Mockito.verify(resourceReservationService).releaseResource("inventory:PROD-001", 1, "HOLD-1");
    }

    private com.example.payment.domain.entity.InventorySyncIssue pendingIssue(String issueType) {
        var issue = com.example.payment.domain.entity.InventorySyncIssue.builder()
                .issueId("ISSUE-1").reservationId("HOLD-1").productId("PROD-001").quantity(1)
                .issueType(issueType).status("PENDING").attemptCount(0).build();
        when(inventorySyncIssueRepository.findByStatusAndIssueTypeInOrderByUpdatedAtAsc(
                org.mockito.ArgumentMatchers.eq("PENDING"), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(issue));
        when(inventorySyncIssueRepository.findById("ISSUE-1")).thenReturn(java.util.Optional.of(issue));
        when(transactionManager.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        return issue;
    }

    @Test
    void rolledBackHoldThatNeverReachedRedisIsResolved() {
        var issue = pendingIssue("ROLLBACK_RELEASE_REQUIRED", 0);
        when(resourceReservationService.releaseUncertainResource("inventory:PROD-001", 1, "HOLD-3")).thenReturn(false);

        job.reconcileInventoryCounters();

        assertEquals("RESOLVED", issue.getStatus());
        assertEquals(0, issue.getAttemptCount());
    }

    @Test
    void rolledBackHoldIsRetriedForAsLongAsRedisIsUnavailable() {
        var issue = pendingIssue("ROLLBACK_RELEASE_REQUIRED", 19);
        when(resourceReservationService.releaseUncertainResource("inventory:PROD-001", 1, "HOLD-3"))
                .thenThrow(new com.example.payment.infrastructure.util.ResourceReservationUnreachableException(
                        "Redis unavailable", null));

        job.reconcileInventoryCounters();

        assertEquals("PENDING", issue.getStatus());
        assertEquals(19, issue.getAttemptCount());
    }

    @Test
    void committedReleaseWithoutARedisReservationStillNeedsReview() {
        var issue = pendingIssue("RELEASE_REDIS_REQUIRED", 19);
        when(resourceReservationService.releaseResource("inventory:PROD-001", 1, "HOLD-3"))
                .thenThrow(new com.example.payment.infrastructure.util.ResourceReservationRejectedException(
                        "code=RESERVATION_NOT_FOUND"));

        job.reconcileInventoryCounters();

        assertEquals("FAILED", issue.getStatus());
    }

    private com.example.payment.domain.entity.InventorySyncIssue pendingIssue(String type, int attempts) {
        var issue = com.example.payment.domain.entity.InventorySyncIssue.builder()
                .issueId("ISSUE-3").reservationId("HOLD-3").productId("PROD-001")
                .quantity(1).issueType(type).status("PENDING").attemptCount(attempts).build();
        when(inventorySyncIssueRepository.findByStatusAndIssueTypeInOrderByUpdatedAtAsc(
                org.mockito.ArgumentMatchers.eq("PENDING"), org.mockito.ArgumentMatchers.argThat(types -> types.contains(type)),
                org.mockito.ArgumentMatchers.any())).thenReturn(List.of(issue));
        when(inventorySyncIssueRepository.findById("ISSUE-3")).thenReturn(java.util.Optional.of(issue));
        when(transactionManager.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        return issue;
    }

    @Test
    void findMismatches_detectsCounterMismatch() {
        var inventory = List.of(stock("PROD-001", 7, 3));
        when(inventoryRepository.findWithoutActiveReservations("", firstPage)).thenReturn(inventory);
        when(resourceReservationService.getResourceStatuses(List.of("inventory:PROD-001")))
                .thenReturn(List.of(Map.of("total", 10, "available", 8, "reserved", 2)));

        List<InventoryReconciliationJob.InventoryMismatch> mismatches = job.findMismatches();

        assertEquals(1, mismatches.size());
        assertEquals("PROD-001", mismatches.get(0).productId());
        assertEquals("COUNTER_MISMATCH", mismatches.get(0).reason());
    }

    @Test
    void findMismatches_detectsMissingRedisKey() {
        var inventory = List.of(stock("PROD-002", 10, 0));
        when(inventoryRepository.findWithoutActiveReservations("", firstPage)).thenReturn(inventory);
        when(resourceReservationService.getResourceStatuses(List.of("inventory:PROD-002")))
                .thenReturn(List.of(Map.of()));

        List<InventoryReconciliationJob.InventoryMismatch> mismatches = job.findMismatches();

        assertEquals(1, mismatches.size());
        assertEquals("MISSING_REDIS_KEY", mismatches.get(0).reason());
    }

    @Test
    void findMismatches_readsInventoryPageByPageWithoutReadingReservationHistory() {
        int pageSize = InventoryReconciliationJob.MISMATCH_SCAN_PAGE_SIZE;
        var first = java.util.stream.IntStream.range(0, pageSize)
                .mapToObj(i -> stock(String.format("PROD-%04d", i), 5, 0)).toList();
        var second = List.of(stock("PROD-9999", 5, 0));
        when(inventoryRepository.findWithoutActiveReservations("", firstPage)).thenReturn(first);
        when(inventoryRepository.findWithoutActiveReservations(String.format("PROD-%04d", pageSize - 1), firstPage))
                .thenReturn(second);
        when(resourceReservationService.getResourceStatuses(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> call.<List<String>>getArgument(0).stream()
                        .map(key -> Map.<String, Object>of("available", key.endsWith("9999") ? 1 : 5, "reserved", 0))
                        .toList());

        List<InventoryReconciliationJob.InventoryMismatch> mismatches = job.findMismatches();

        assertEquals(List.of("PROD-9999"), mismatches.stream()
                .map(InventoryReconciliationJob.InventoryMismatch::productId).toList());
        org.mockito.Mockito.verify(resourceReservationService, org.mockito.Mockito.times(2))
                .getResourceStatuses(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verifyNoInteractions(inventoryReservationRecordRepository);
    }

    private static InventoryRepository.StockCount stock(String productId, int available, int reserved) {
        return new InventoryRepository.StockCount() {
            @Override public String getProductId() { return productId; }
            @Override public Integer getAvailableQuantity() { return available; }
            @Override public Integer getReservedQuantity() { return reserved; }
        };
    }
}
