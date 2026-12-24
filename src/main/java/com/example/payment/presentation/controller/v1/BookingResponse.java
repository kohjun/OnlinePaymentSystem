package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingView;
import com.example.payment.application.service.booking.NextAction;
import com.example.payment.domain.model.booking.BookingStatus;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.ZoneId;

/**
 * 모든 시각은 예약한 시간의 {@code timeZone} 오프셋으로 표시한다.
 *
 * @param pollAfterSeconds 만료 말고도 상태가 저절로 바뀔 수 있을 때만 있다
 */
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
        Checkout checkout,
        NextAction nextAction,
        Integer pollAfterSeconds,
        String createdAt,
        String updatedAt
) {

    record BookedSlot(String slotId, String offeringId, String title, String startsAt, String endsAt) {
    }

    /** @param name 연락처와 함께 SERVER 키에만 보인다. 에이전트에게는 고객의 개인정보를 주지 않는다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Customer(String reference, String name, String phone) {
    }

    record Checkout(String url) {
    }

    private static final int POLL_AFTER_SECONDS = 15;

    /** @param showContact 고객이 결제 페이지에 입력한 이름과 연락처를 넣으려면 true */
    static BookingResponse of(BookingView booking, boolean showContact) {
        boolean changesByItself = booking.status() == BookingStatus.AWAITING_PAYMENT
                || booking.status() == BookingStatus.PAYMENT_PROCESSING;
        ZoneId zone = ZoneId.of(booking.timeZone());
        return new BookingResponse(booking.bookingId(), booking.status(),
                new BookedSlot(booking.slotId(), booking.offeringId(), booking.offeringTitle(),
                        Times.format(booking.startsAt(), zone), Times.format(booking.endsAt(), zone)),
                booking.quantity(), Money.krw(booking.totalPrice()),
                new Customer(booking.customerReference(), showContact ? booking.customerName() : null,
                        showContact ? booking.customerPhone() : null),
                Times.format(booking.refundableUntil(), zone), Times.format(booking.expiresAt(), zone),
                booking.checkoutToken() != null ? new Checkout(CheckoutPageController.url(booking.checkoutToken())) : null,
                booking.nextAction(), changesByItself ? POLL_AFTER_SECONDS : null,
                Times.format(booking.createdAt(), zone), Times.format(booking.updatedAt(), zone));
    }
}
