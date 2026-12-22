package com.example.payment.application.service;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class InventoryHoldServiceTest {

    private final ResourceReservationService resources = mock(ResourceReservationService.class);
    private final InventoryRepository inventories = mock(InventoryRepository.class);
    private final InventoryReservationRecordRepository reservations = mock(InventoryReservationRecordRepository.class);
    private final InventorySyncIssueService syncIssues = mock(InventorySyncIssueService.class);
    private final InventoryReleasePolicy releasePolicy = mock(InventoryReleasePolicy.class);

    private final InventoryHoldService holds = new InventoryHoldService(resources, inventories, reservations,
            syncIssues, releasePolicy, mock(InventorySyncIssueRepository.class),
            mock(ReservationAuthorizationFence.class));

    @BeforeEach
    void databaseHasNoStock() {
        when(reservations.findByIdForUpdate("RES-1")).thenReturn(Optional.empty());
        when(inventories.findByIdForUpdate("PROD-1")).thenReturn(Optional.of(Inventory.builder()
                .productId("PROD-1").totalQuantity(1).availableQuantity(0).reservedQuantity(0).build()));
    }

    @Test
    void redisShortageLeavesNothingToRelease() {
        redisGrantsHold(false);

        assertThrows(InventoryHoldService.InsufficientInventoryException.class, this::hold);

        verify(resources, never()).releaseResource(any(), anyInt(), any());
        verifyNoInteractions(syncIssues);
    }

    @Test
    void databaseShortageReleasesRedisHoldWithoutWaitingForRollback() {
        redisGrantsHold(true);

        assertThrows(InventoryHoldService.InsufficientInventoryException.class, this::hold);

        verify(resources).releaseResource("inventory:PROD-1", 1, "RES-1");
        verify(inventories, never()).saveAndFlush(any());
        verifyNoInteractions(syncIssues);
    }

    @Test
    void failedRedisReleaseIsQueuedAndStillReportsShortage() {
        redisGrantsHold(true);
        var redisDown = new ResourceReservationInfrastructureException("redis down");
        when(resources.releaseResource("inventory:PROD-1", 1, "RES-1")).thenThrow(redisDown);

        assertThrows(InventoryHoldService.InsufficientInventoryException.class, this::hold);

        verify(syncIssues).record("RES-1", "PROD-1", 1, "ROLLBACK_RELEASE_REQUIRED", redisDown);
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

    private void redisGrantsHold(boolean granted) {
        when(resources.reserveResource(eq("inventory:PROD-1"), eq(1), any(Duration.class), eq("RES-1")))
                .thenReturn(granted);
    }

    private void hold() {
        holds.hold("RES-1", "PROD-1", "CUST-1", 1, LocalDateTime.now().plusMinutes(30),
                "AUCTION_WINNER", "AUCTION_SETTLEMENT", "AUCTSET-1");
    }
}
