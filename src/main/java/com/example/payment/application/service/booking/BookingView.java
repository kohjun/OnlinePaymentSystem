package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingCancellation;
import com.example.payment.domain.model.booking.BookingStatus;

import java.time.Instant;

/**
 * 조회 시점의 예약.
 *
 * @param status        기한이 지났으면 만료 작업이 아직 돌지 않았어도 EXPIRED
 * @param customerName  고객이 결제 페이지에서 입력하기 전에는 null
 * @param customerPhone 고객이 결제 페이지에서 입력하기 전에는 null
 * @param expiresAt     결제 전 예약에만 있고 그 밖에는 null
 * @param checkoutToken 결제를 기다리는 예약에만 있고 그 밖에는 null
 * @param cancellation  가장 최근의 취소 요청. 요청한 적이 없으면 null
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
        String customerName,
        String customerPhone,
        Instant refundableUntil,
        Instant expiresAt,
        String checkoutToken,
        CancellationView cancellation,
        NextAction nextAction,
        Instant createdAt,
        Instant updatedAt
) {

    static BookingView of(Booking booking, Instant now) {
        boolean lapsed = booking.isLapsedAt(now);
        return of(booking, lapsed ? BookingStatus.EXPIRED : booking.getStatus(),
                booking.getCustomerName(), booking.getCustomerPhone(), booking.getCancellation(),
                lapsed ? booking.getExpiresAt() : booking.getUpdatedAt());
    }

    /** 처음 만들었을 때의 응답. 선점할 때 고정된 값만 쓰므로 나중에 상태가 바뀌어도 같은 내용이 나온다. */
    static BookingView asCreated(Booking booking) {
        return of(booking, BookingStatus.HELD, null, null, null, booking.getCreatedAt());
    }

    private static BookingView of(Booking booking, BookingStatus status, String customerName, String customerPhone,
                                  BookingCancellation cancellation, Instant updatedAt) {
        return new BookingView(booking.getBookingId(), status, booking.getSlotId(), booking.getOfferingId(),
                booking.getOfferingTitle(), booking.getStartsAt(), booking.getEndsAt(), booking.getTimeZone(),
                booking.getQuantity(), booking.getTotalPrice(), booking.getCustomerReference(),
                customerName, customerPhone, booking.getRefundableUntil(),
                status.expires() ? booking.getExpiresAt() : null,
                status == BookingStatus.AWAITING_PAYMENT ? booking.getCheckoutToken() : null,
                cancellation != null ? CancellationView.of(cancellation) : null,
                NextAction.of(booking, status), booking.getCreatedAt(), updatedAt);
    }
}
