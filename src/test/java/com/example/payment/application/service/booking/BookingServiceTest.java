package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.repository.BookingRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BookingServiceTest {

    private final BookingRepository bookings = mock(BookingRepository.class);
    private final BookingWriter writer = mock(BookingWriter.class);
    private final BookingService service = new BookingService(bookings, writer);

    /** 지난 선점을 찾은 뒤 저장하기 전에 기한이 지나면 만료된 예약이 진행 중인 예약으로 보일 수 있다. */
    @Test
    void holdThatEndsWhileRepeatingIsReplacedInsteadOfReturned() {
        BookingCaller caller = new BookingCaller("tenant-1", "key-1", null, true, false, 20);
        BookingRequest request = new BookingRequest("slot-1", 2, "cust-1", 70000L, 10);
        BookingView fresh = view(BookingStatus.HELD);
        when(bookings.findLapsedInSlot(any(), any(), any())).thenReturn(List.of());
        when(writer.create(caller, null, request))
                .thenReturn(new CreatedBooking(view(BookingStatus.EXPIRED), true))
                .thenReturn(new CreatedBooking(fresh, false));

        assertSame(fresh, service.createOrResume(caller, request));
        verify(bookings, times(2)).findLapsedInSlot(any(), any(), any());
    }

    private static BookingView view(BookingStatus status) {
        Instant now = Instant.now();
        return new BookingView("bkg_1", status, "slot-1", "pottery", "도자기 클래스", now, now, "Asia/Seoul", 2, 70000,
                "cust-1", null, null, null, null, null, null, null, now, now);
    }
}
