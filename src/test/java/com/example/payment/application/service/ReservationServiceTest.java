package com.example.payment.application.service;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.exception.ReservationException;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        verifyNoInteractions(reservations, syncIssues, cacheService);
    }

    @Test
    void unknownReserveResultIsRecordedWhenItCannotBeReturned() {
        whenReserving().thenThrow(reserveTimeout);
        whenReleasing().thenThrow(releaseTimeout);

        assertSame(reserveTimeout, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(syncIssues).record(reservationId, "PRODUCT-1", 2, "ROLLBACK_RELEASE_REQUIRED", releaseTimeout);
        verifyNoInteractions(reservations, cacheService);
    }

    @Test
    void databaseFailureReturnsTheHold() {
        whenReserving().thenReturn(true);
        when(reservations.saveAndFlush(any(InventoryReservationRecord.class))).thenThrow(databaseFailure);
        whenReleasing().thenReturn(true);

        assertSame(databaseFailure, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(redis).releaseUncertainResource(KEY, 2, reservationId);
        verifyNoInteractions(syncIssues, cacheService);
    }

    @Test
    void databaseFailureIsRecordedWhenTheHoldCannotBeReturned() {
        whenReserving().thenReturn(true);
        when(reservations.saveAndFlush(any(InventoryReservationRecord.class))).thenThrow(databaseFailure);
        whenReleasing().thenThrow(releaseTimeout);

        assertSame(databaseFailure, assertThrows(ReservationException.class, this::reserve).getCause());

        String reservationId = attemptedReservationId();
        verify(syncIssues).record(reservationId, "PRODUCT-1", 2, "ROLLBACK_RELEASE_REQUIRED", releaseTimeout);
        verifyNoInteractions(cacheService);
    }

    @Test
    void originalFailureSurvivesWhenTheRecordCannotBeSaved() {
        whenReserving().thenReturn(true);
        when(reservations.saveAndFlush(any(InventoryReservationRecord.class))).thenThrow(databaseFailure);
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
        verifyNoInteractions(reservations, syncIssues, cacheService);
    }

    @Test
    void successfulReservationKeepsItsHold() {
        whenReserving().thenReturn(true);

        ReservationService.ReservationResult result = reserve();

        assertNotNull(result);
        assertEquals(attemptedReservationId(), result.getReservation().getReservationId());
        verify(redis, never()).releaseUncertainResource(anyString(), anyInt(), anyString());
        verifyNoInteractions(syncIssues);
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
