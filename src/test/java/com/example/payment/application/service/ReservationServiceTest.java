package com.example.payment.application.service;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.exception.ReservationException;
import com.example.payment.domain.model.reservation.InventoryReservation;
import com.example.payment.domain.model.reservation.ReservationStatus;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.infrastructure.persistence.redis.repository.CacheService;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

    private static final String KEY = "inventory:PRODUCT-1";

    @Mock private CacheService cacheService;
    @Mock private ResourceReservationService redis;
    @Mock private InventoryReservationRecordRepository reservations;
    @Mock private InventorySyncIssueService syncIssues;
    @Mock private InventoryHoldService holds;

    @InjectMocks private ReservationService service;

    private final ResourceReservationInfrastructureException reserveTimeout =
            new ResourceReservationInfrastructureException("Redis reservation timed out");
    private final ResourceReservationInfrastructureException releaseTimeout =
            new ResourceReservationInfrastructureException("Redis release timed out");
    private final DataIntegrityViolationException databaseFailure =
            new DataIntegrityViolationException("reservation was not saved");

    @Test
    void unknownReserveResultIsReturnedImmediately() {
        whenReserving().thenThrow(reserveTimeout);

        assertSame(reserveTimeout, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(redis).releaseUncertainResource(KEY, 2, reservationId);
        verifyNoInteractions(holds, syncIssues, cacheService);
    }

    @Test
    void unknownReserveResultIsRecordedWhenItCannotBeReturned() {
        whenReserving().thenThrow(reserveTimeout);
        whenReleasing().thenThrow(releaseTimeout);

        assertSame(reserveTimeout, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(syncIssues).record(reservationId, "PRODUCT-1", 2, "ROLLBACK_RELEASE_REQUIRED", releaseTimeout);
        verifyNoInteractions(holds, cacheService);
    }

    @Test
    void databaseFailureReturnsTheHold() {
        whenReserving().thenReturn(true);
        whenRecording().thenThrow(databaseFailure);
        whenReleasing().thenReturn(true);

        assertSame(databaseFailure, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(redis).releaseUncertainResource(KEY, 2, reservationId);
        verifyNoInteractions(syncIssues, cacheService);
    }

    @Test
    void databaseFailureIsRecordedWhenTheHoldCannotBeReturned() {
        whenReserving().thenReturn(true);
        whenRecording().thenThrow(databaseFailure);
        whenReleasing().thenThrow(releaseTimeout);

        assertSame(databaseFailure, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(syncIssues).record(reservationId, "PRODUCT-1", 2, "ROLLBACK_RELEASE_REQUIRED", releaseTimeout);
        verifyNoInteractions(cacheService);
    }

    @Test
    void originalFailureSurvivesWhenTheRecordCannotBeSaved() {
        whenReserving().thenReturn(true);
        whenRecording().thenThrow(databaseFailure);
        whenReleasing().thenThrow(releaseTimeout);
        when(syncIssues.record(anyString(), anyString(), anyInt(), anyString(), any()))
                .thenThrow(new IllegalStateException("database is down"));

        assertSame(databaseFailure, assertThrows(ReservationException.class, this::reserve).getCause());
    }

    @Test
    void insufficientStockHasNothingToReturn() {
        whenReserving().thenReturn(false);

        assertNull(reserve());

        verify(redis, never()).releaseUncertainResource(anyString(), anyInt(), anyString());
        verifyNoInteractions(holds, syncIssues, cacheService);
    }

    @Test
    void databaseShortageIsReportedAsSoldOutAndReturnsTheRedisHold() {
        whenReserving().thenReturn(true);
        whenRecording().thenThrow(new InventoryHoldService.InsufficientInventoryException("PRODUCT-1", 2));

        assertNull(reserve());

        String reservationId = attemptedReservationId();
        verify(redis).releaseUncertainResource(KEY, 2, reservationId);
        verifyNoInteractions(syncIssues, cacheService);
    }

    @Test
    void successfulReservationKeepsItsHold() {
        whenReserving().thenReturn(true);

        ReservationService.ReservationResult result = reserve();

        assertNotNull(result);
        String reservationId = attemptedReservationId();
        assertEquals(reservationId, result.getReservation().getReservationId());
        verify(holds).recordStandaloneHold(reservationId, "PRODUCT-1", "CUSTOMER-1", 2,
                result.getReservation().getExpiresAt());
        verify(redis, never()).releaseUncertainResource(anyString(), anyInt(), anyString());
        verifyNoInteractions(syncIssues);
    }

    @Test
    void cancellingAStandaloneHoldReturnsBothLedgers() {
        cachedReservation();
        when(reservations.findById("RES-1")).thenReturn(Optional.of(InventoryReservationRecord.builder()
                .reservationId("RES-1").sourceType(InventoryHoldService.STANDALONE_SOURCE).build()));
        when(holds.releaseStandaloneHold("RES-1")).thenReturn(true, false);

        assertTrue(service.cancelReservation("TX-1", "RES-1", "CUSTOMER-1"));
        cachedReservation();
        assertFalse(service.cancelReservation("TX-1", "RES-1", "CUSTOMER-1"));

        verifyNoInteractions(redis);
        verify(reservations, never()).save(any());
    }

    @Test
    void cancellingAnOlderHoldLeavesTheDatabaseStockAlone() {
        cachedReservation();
        InventoryReservationRecord older = InventoryReservationRecord.builder()
                .reservationId("RES-1").status("RESERVED").build();
        when(reservations.findById("RES-1")).thenReturn(Optional.of(older));
        when(redis.releaseResource(KEY, 2, "RES-1")).thenReturn(true);

        assertTrue(service.cancelReservation("TX-1", "RES-1", "CUSTOMER-1"));

        assertEquals("CANCELLED", older.getStatus());
        verify(reservations).save(older);
        verifyNoInteractions(holds);
    }

    private void cachedReservation() {
        when(cacheService.getCachedObject("reservation:RES-1", InventoryReservation.class))
                .thenReturn(InventoryReservation.builder().reservationId("RES-1").productId("PRODUCT-1")
                        .customerId("CUSTOMER-1").quantity(2).status(ReservationStatus.RESERVED).build());
    }

    private org.mockito.stubbing.OngoingStubbing<InventoryReservationRecord> whenRecording() {
        return when(holds.recordStandaloneHold(anyString(), eq("PRODUCT-1"), eq("CUSTOMER-1"), eq(2), any()));
    }

    private org.mockito.stubbing.OngoingStubbing<Boolean> whenReserving() {
        return when(redis.reserveResource(eq(KEY), eq(2), any(Duration.class), anyString()));
    }

    private org.mockito.stubbing.OngoingStubbing<Boolean> whenReleasing() {
        return when(redis.releaseUncertainResource(eq(KEY), eq(2), anyString()));
    }

    private ReservationService.ReservationResult reserve() {
        return service.reserveInventory("TX-1", "PRODUCT-1", "CUSTOMER-1", 2, "test");
    }

    private String attemptedReservationId() {
        ArgumentCaptor<String> reservationId = ArgumentCaptor.forClass(String.class);
        verify(redis).reserveResource(eq(KEY), eq(2), any(Duration.class), reservationId.capture());
        return reservationId.getValue();
    }
}
