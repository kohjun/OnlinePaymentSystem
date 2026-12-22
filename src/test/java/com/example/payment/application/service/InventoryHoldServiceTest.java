package com.example.payment.application.service;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 선점이 끝난 뒤 Redis 수량을 돌려줄지, 돌려주지 못하면 무엇을 남길지 정하는 콜백과
 * Redis가 놓친 재고 승계를 다시 반영하는 순서를 검증한다.
 */
class InventoryHoldServiceTest {

    private static final String KEY = "inventory:PROD-1";

    private final ResourceReservationService resources = mock(ResourceReservationService.class);
    private final InventoryRepository inventories = mock(InventoryRepository.class);
    private final InventoryReservationRecordRepository reservations = mock(InventoryReservationRecordRepository.class);
    private final InventorySyncIssueService issues = mock(InventorySyncIssueService.class);
    private final InventorySyncIssueRepository syncIssues = mock(InventorySyncIssueRepository.class);
    private final InventoryReleasePolicy releasePolicy = mock(InventoryReleasePolicy.class);
    private final Map<String, InventorySyncIssue> savedIssues = new LinkedHashMap<>();
    private final List<Runnable> handedOff = new ArrayList<>();
    private final InventoryHoldService holds = new InventoryHoldService(resources, inventories, reservations, issues,
            releasePolicy, syncIssues,
            mock(ReservationAuthorizationFence.class), handedOff::add);

    @BeforeEach
    void beginTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        when(inventories.findByIdForUpdate("PROD-1")).thenReturn(Optional.of(Inventory.builder()
                .productId("PROD-1").totalQuantity(1).availableQuantity(1).reservedQuantity(0).build()));
        when(reservations.saveAndFlush(any(InventoryReservationRecord.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @AfterEach
    void clearTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @ParameterizedTest(name = "quantity returned={0}")
    @ValueSource(booleans = {true, false})
    void unansweredReservationIsReturnedAwayFromTheRequestThread(boolean returned) {
        redisDoesNotAnswer();
        when(resources.releaseUncertainResource(KEY, 1, "HOLD-1")).thenReturn(returned);

        assertThrows(ResourceReservationInfrastructureException.class, this::hold);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        // 요청 스레드는 DB 연결을 쥔 채 Redis를 기다리지 않는다.
        verify(resources, never()).releaseUncertainResource(anyString(), anyInt(), anyString());
        handedOff.forEach(Runnable::run);
        verify(resources).releaseUncertainResource(KEY, 1, "HOLD-1");
        verifyNoInteractions(issues);
    }

    @Test
    void unansweredReservationThatCannotBeReturnedIsRecorded() {
        redisDoesNotAnswer();
        var unavailable = new ResourceReservationInfrastructureException("Redis unavailable");
        when(resources.releaseUncertainResource(KEY, 1, "HOLD-1")).thenThrow(unavailable);

        assertThrows(ResourceReservationInfrastructureException.class, this::hold);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        handedOff.forEach(Runnable::run);

        verify(issues).record("HOLD-1", "PROD-1", 1, "ROLLBACK_RELEASE_REQUIRED", unavailable);
    }

    @Test
    void soldOutHoldHasNothingToReturn() {
        when(resources.reserveResource(any(), anyInt(), any(), any())).thenReturn(false);

        assertThrows(InventoryHoldService.InsufficientInventoryException.class, this::hold);
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        assertNothingReturned();
    }

    @Test
    void committedHoldKeepsItsRedisQuantity() {
        when(resources.reserveResource(any(), anyInt(), any(), any())).thenReturn(true);

        hold();
        complete(TransactionSynchronization.STATUS_COMMITTED);

        assertNothingReturned();
    }

    @Test
    void holdRolledBackByItsCallerIsReturned() {
        when(resources.reserveResource(any(), anyInt(), any(), any())).thenReturn(true);

        hold();
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(resources).releaseResource(KEY, 1, "HOLD-1");
        verifyNoInteractions(issues);
    }

    @ParameterizedTest(name = "redis return fails={0}")
    @ValueSource(booleans = {false, true})
    void databaseShortageReturnsTheRedisQuantityEvenWhenTheCallerCommits(boolean returnFails) {
        when(resources.reserveResource(any(), anyInt(), any(), any())).thenReturn(true);
        when(inventories.findByIdForUpdate("PROD-1")).thenReturn(Optional.of(Inventory.builder()
                .productId("PROD-1").totalQuantity(1).availableQuantity(0).reservedQuantity(0).build()));
        var redisDown = new ResourceReservationInfrastructureException("redis down");
        if (returnFails) {
            when(resources.releaseResource(KEY, 1, "HOLD-1")).thenThrow(redisDown);
        }

        assertThrows(InventoryHoldService.InsufficientInventoryException.class, this::hold);
        complete(TransactionSynchronization.STATUS_COMMITTED);

        verify(resources).releaseResource(KEY, 1, "HOLD-1");
        verify(inventories, never()).saveAndFlush(any());
        if (returnFails) {
            verify(issues).record("HOLD-1", "PROD-1", 1, "ROLLBACK_RELEASE_REQUIRED", redisDown);
        } else {
            verifyNoInteractions(issues);
        }
    }

    @Test
    void unresolvedPaymentKeepsTheOfferAndItsStock() {
        InventoryReservationRecord paying = InventoryReservationRecord.builder()
                .reservationId("RES-PAYING").productId("PROD-1").customerId("CUST-1").quantity(1)
                .status("RESERVED").build();
        when(reservations.findByIdForUpdate("RES-PAYING")).thenReturn(Optional.of(paying));
        when(releasePolicy.mayRelease(paying)).thenReturn(false);

        assertFalse(holds.mayExpireOffer("RES-PAYING"));
        assertThrows(IllegalStateException.class, () -> holds.handOver("RES-PAYING", "RES-2", "CUST-2",
                LocalDateTime.now().plusMinutes(30), "AUCTION_WINNER", "AUCTION_SETTLEMENT", "AUCTSET-2"));

        assertEquals("RESERVED", paying.getStatus());
        verify(reservations, never()).saveAndFlush(any());
        verifyNoInteractions(resources);
    }

    @Test
    void handOversThatRedisMissedAreReplayedOldestFirst() {
        InventoryReservationRecord first = reservation("RES-A", "AUCTION_WINNER", "RESERVED");
        InventoryReservationRecord second = handOver(first, "RES-B");
        InventoryReservationRecord third = handOver(second, "RES-C");

        holds.applyPendingHandOver(third);

        InOrder moves = inOrder(resources);
        moves.verify(resources).handOverResource(KEY, 1, "RES-A", "RES-B");
        moves.verify(resources).handOverResource(KEY, 1, "RES-B", "RES-C");
        moves.verifyNoMoreInteractions();
    }

    @Test
    void replayStopsAtTheHandOverThatReconciliationAlreadyApplied() {
        InventoryReservationRecord second = handOver(reservation("RES-A", "RAFFLE_WINNER", "RESERVED"), "RES-B");
        InventorySyncIssue applied = savedIssues.values().iterator().next();
        InventoryReservationRecord third = handOver(second, "RES-C");
        applied.setStatus("RESOLVED");

        holds.applyPendingHandOver(third);

        verify(resources).handOverResource(KEY, 1, "RES-B", "RES-C");
        verify(resources, never()).handOverResource(KEY, 1, "RES-A", "RES-B");
    }

    @Test
    void failedReplayReachesTheCallerAndStaysPending() {
        InventoryReservationRecord successor = handOver(
                reservation("RES-A", "AUCTION_WINNER", "RESERVED"), "RES-B");
        var redisDown = new ResourceReservationInfrastructureException("redis down");
        when(resources.handOverResource(KEY, 1, "RES-A", "RES-B")).thenThrow(redisDown);

        assertSame(redisDown, assertThrows(ResourceReservationInfrastructureException.class,
                () -> holds.applyPendingHandOver(successor)));

        assertEquals("PENDING", savedIssues.values().iterator().next().getStatus());
    }

    @ParameterizedTest(name = "origin={0}, status={1}")
    @CsvSource({"DIRECT_INTENT, RESERVED", "CHECKOUT, RESERVED", "AUCTION_WINNER, EXPIRED", "RAFFLE_WINNER, CANCELLED"})
    void holdsThatCannotOweAHandOverAreNotLookedUp(String origin, String status) {
        holds.applyPendingHandOver(reservation("RES-1", origin, status));

        verifyNoInteractions(syncIssues, resources);
    }

    private InventoryReservationRecord handOver(InventoryReservationRecord expired, String reservationId) {
        when(reservations.findByIdForUpdate(expired.getReservationId())).thenReturn(Optional.of(expired));
        when(releasePolicy.mayRelease(expired)).thenReturn(true);
        when(syncIssues.save(any(InventorySyncIssue.class))).thenAnswer(invocation -> {
            InventorySyncIssue issue = invocation.getArgument(0);
            savedIssues.put(issue.getIssueId(), issue);
            return issue;
        });
        when(syncIssues.findById(anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(savedIssues.get(invocation.<String>getArgument(0))));
        return holds.handOver(expired.getReservationId(), reservationId, "CUST-2",
                LocalDateTime.now().plusMinutes(30), expired.getOrigin(), "AUCTION_SETTLEMENT", "AUCTSET-2");
    }

    private InventoryReservationRecord reservation(String reservationId, String origin, String status) {
        return InventoryReservationRecord.builder().reservationId(reservationId).productId("PROD-1")
                .customerId("CUST-1").quantity(1).origin(origin).status(status).build();
    }

    private void redisDoesNotAnswer() {
        when(resources.reserveResource(any(), anyInt(), any(), any()))
                .thenThrow(new ResourceReservationInfrastructureException("Redis reservation failed"));
    }

    private InventoryReservationRecord hold() {
        return holds.hold("HOLD-1", "PROD-1", "CUST-1", 1, LocalDateTime.now().plusMinutes(10),
                "DIRECT_INTENT", "TOSS_INTENT", "INTENT-1");
    }

    private void complete(int status) {
        List<TransactionSynchronization> callbacks = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clearSynchronization();
        callbacks.forEach(callback -> callback.afterCompletion(status));
    }

    private void assertNothingReturned() {
        assertEquals(List.of(), handedOff);
        verify(resources, never()).releaseResource(anyString(), anyInt(), anyString());
        verifyNoInteractions(issues);
    }
}
