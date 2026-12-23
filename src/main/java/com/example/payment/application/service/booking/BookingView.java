package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;

import java.time.Instant;

/**
 * 조회 시점의 예약.
 *
 * @param status    기한이 지났으면 만료 작업이 아직 돌지 않았어도 EXPIRED
 * @param expiresAt 결제 전 예약에만 있고 그 밖에는 null
 */
public record BookingView(
        String bookingId,
        BookingStatus status,
        String slotId,
        String offeringId,
        String offeringTitle,
        Instant startsAt,
        Instant endsAt,
        String timeZone,
        int quantity,
        long totalPrice,
        String customerReference,
        Instant refundableUntil,
        Instant expiresAt,
        NextAction nextAction,
        Instant createdAt,
        Instant updatedAt
) {

    static BookingView of(Booking booking, Instant now) {
        return booking.isLapsedAt(now)
                ? of(booking, BookingStatus.EXPIRED, booking.getExpiresAt())
                : of(booking, booking.getStatus(), booking.getUpdatedAt());
    }

    /** 처음 만들었을 때의 응답. 선점할 때 고정된 값만 쓰므로 나중에 상태가 바뀌어도 같은 내용이 나온다. */
    static BookingView asCreated(Booking booking) {
        return of(booking, BookingStatus.HELD, booking.getCreatedAt());
    }

    private static BookingView of(Booking booking, BookingStatus status, Instant updatedAt) {
        return new BookingView(booking.getBookingId(), status, booking.getSlotId(), booking.getOfferingId(),
                booking.getOfferingTitle(), booking.getStartsAt(), booking.getEndsAt(), booking.getTimeZone(),
                booking.getQuantity(), booking.getTotalPrice(), booking.getCustomerReference(),
                booking.getRefundableUntil(), status == BookingStatus.HELD ? booking.getExpiresAt() : null,
                NextAction.of(status), booking.getCreatedAt(), updatedAt);
    }
}
