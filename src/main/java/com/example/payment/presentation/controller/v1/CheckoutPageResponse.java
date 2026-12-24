package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCheckoutService.Checkout;
import com.example.payment.application.service.booking.BookingCheckoutService.PaymentWindow;
import com.example.payment.application.service.booking.BookingView;
import com.example.payment.domain.model.booking.BookingStatus;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.ZoneId;

/**
 * 결제 페이지가 보여주는 예약. 링크를 받은 다른 사람도 열 수 있으므로 입력한 이름과 연락처는 넣지 않는다.
 *
 * @param merchantName 다른 사업자의 예약일 때만 있다
 * @param payment 이름과 연락처를 저장한 응답에만 있다. 결제할 금액이 없으면 없다
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record CheckoutPageResponse(
        BookingStatus status,
        String merchantName,
        String title,
        String startsAt,
        String endsAt,
        int quantity,
        long totalPrice,
        String refundableUntil,
        String expiresAt,
        PaymentWindow payment
) {

    static CheckoutPageResponse of(Checkout page, PaymentWindow payment) {
        BookingView booking = page.booking();
        ZoneId zone = ZoneId.of(booking.timeZone());
        return new CheckoutPageResponse(booking.status(), page.merchantName(), booking.offeringTitle(),
                Times.format(booking.startsAt(), zone), Times.format(booking.endsAt(), zone),
                booking.quantity(), booking.totalPrice(), Times.format(booking.refundableUntil(), zone),
                Times.format(booking.expiresAt(), zone), payment);
    }
}
