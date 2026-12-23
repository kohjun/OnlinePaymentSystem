package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingView;
import com.example.payment.application.service.booking.NextAction;
import com.example.payment.domain.model.booking.BookingStatus;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.ZoneId;

/** 모든 시각은 예약한 시간의 {@code timeZone} 오프셋으로 표시한다. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record BookingResponse(
        String bookingId,
        BookingStatus status,
        BookedSlot slot,
        int quantity,
        Money totalPrice,
        Customer customer,
        String refundableUntil,
        String expiresAt,
        NextAction nextAction,
        String createdAt,
        String updatedAt
) {

    record BookedSlot(String slotId, String offeringId, String title, String startsAt, String endsAt) {
    }

    record Customer(String reference) {
    }

    static BookingResponse of(BookingView booking) {
        ZoneId zone = ZoneId.of(booking.timeZone());
        return new BookingResponse(booking.bookingId(), booking.status(),
                new BookedSlot(booking.slotId(), booking.offeringId(), booking.offeringTitle(),
                        Times.format(booking.startsAt(), zone), Times.format(booking.endsAt(), zone)),
                booking.quantity(), Money.krw(booking.totalPrice()), new Customer(booking.customerReference()),
                Times.format(booking.refundableUntil(), zone), Times.format(booking.expiresAt(), zone),
                booking.nextAction(), Times.format(booking.createdAt(), zone), Times.format(booking.updatedAt(), zone));
    }
}
