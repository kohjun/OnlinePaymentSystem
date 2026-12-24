package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingView;
import com.example.payment.application.service.booking.CancellationView;
import com.example.payment.application.service.booking.NextAction;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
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
        Cancellation cancellation,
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

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Cancellation(CancellationStatus status, Money refund, String reason, String rejectionReason,
                        String requestedAt, String completedAt) {

        private static Cancellation of(CancellationView cancellation, ZoneId zone) {
            return new Cancellation(cancellation.status(), Money.krw(cancellation.refund()), cancellation.reason(),
                    cancellation.rejectionReason(), Times.format(cancellation.requestedAt(), zone),
                    Times.format(cancellation.completedAt(), zone));
        }
    }

    private static final int POLL_AFTER_SECONDS = 15;
    /** 사업자가 승인할 때까지. 사람이 결정하므로 더 드물게 확인한다. */
    private static final int APPROVAL_POLL_AFTER_SECONDS = 300;

    /** @param showContact 고객이 결제 페이지에 입력한 이름과 연락처를 넣으려면 true */
    static BookingResponse of(BookingView booking, boolean showContact) {
        ZoneId zone = ZoneId.of(booking.timeZone());
        return new BookingResponse(booking.bookingId(), booking.status(),
                new BookedSlot(booking.slotId(), booking.offeringId(), booking.offeringTitle(),
                        Times.format(booking.startsAt(), zone), Times.format(booking.endsAt(), zone)),
                booking.quantity(), Money.krw(booking.totalPrice()),
                new Customer(booking.customerReference(), showContact ? booking.customerName() : null,
                        showContact ? booking.customerPhone() : null),
                Times.format(booking.refundableUntil(), zone), Times.format(booking.expiresAt(), zone),
                booking.checkoutToken() != null ? new Checkout(CheckoutPageController.url(booking.checkoutToken())) : null,
                booking.cancellation() != null ? Cancellation.of(booking.cancellation(), zone) : null,
                booking.nextAction(), pollAfterSeconds(booking),
                Times.format(booking.createdAt(), zone), Times.format(booking.updatedAt(), zone));
    }

    /** @return 저절로 바뀔 상태가 아니면 null */
    private static Integer pollAfterSeconds(BookingView booking) {
        if (booking.status() == BookingStatus.AWAITING_PAYMENT || booking.status() == BookingStatus.PAYMENT_PROCESSING) {
            return POLL_AFTER_SECONDS;
        }
        if (booking.cancellation() == null) {
            return null;
        }
        return switch (booking.cancellation().status()) {
            case AWAITING_APPROVAL -> APPROVAL_POLL_AFTER_SECONDS;
            case PROCESSING -> POLL_AFTER_SECONDS;
            case COMPLETED, REJECTED, FAILED -> null;
        };
    }
}
