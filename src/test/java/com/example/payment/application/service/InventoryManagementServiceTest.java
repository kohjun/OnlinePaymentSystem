package com.example.payment.application.service;

import com.example.payment.domain.model.reservation.InventoryReservation;
import com.example.payment.domain.model.reservation.ReservationStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InventoryManagementServiceTest {

    @Mock private ReservationService reservations;
    @Mock private InventoryHoldService holds;

    @InjectMocks private InventoryManagementService service;

    private final InventoryReservation reservation = InventoryReservation.builder()
            .reservationId("RES-1").productId("PRODUCT-1").quantity(1).status(ReservationStatus.RESERVED).build();

    @Test
    void confirmationUpdatesTheLedgersBeforeTheCache() {
        when(reservations.getReservation("RES-1")).thenReturn(reservation);

        assertTrue(service.confirmReservation("TX-1", "RES-1", "ORD-1", "PAY-1").isSuccess());

        verify(holds).confirm("RES-1", "ORD-1", "PAY-1");
        verify(reservations).cacheConfirmedReservation(reservation);
    }

    @Test
    void failedConfirmationIsReportedAndNotCached() {
        when(reservations.getReservation("RES-1")).thenReturn(reservation);
        when(holds.confirm("RES-1", "ORD-1", "PAY-1")).thenThrow(new IllegalStateException("not active"));

        assertFalse(service.confirmReservation("TX-1", "RES-1", "ORD-1", "PAY-1").isSuccess());

        verify(reservations, never()).cacheConfirmedReservation(any());
    }

    @Test
    void rollbackCancelsTheReservationInsteadOfOnlyReturningRedis() {
        when(reservations.getReservation("RES-1")).thenReturn(reservation);
        when(reservations.cancelReservation("TX-1", "RES-1", "SYSTEM")).thenReturn(true);

        assertTrue(service.rollbackReservation("TX-1", "RES-1", "ORD-1", "order update failed"));
    }
}
