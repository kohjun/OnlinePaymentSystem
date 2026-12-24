package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookingCancellation;
import com.example.payment.domain.model.booking.CancellationStatus;

import java.time.Instant;

/**
 * 예약의 가장 최근 취소 요청.
 *
 * @param refund          돌려줄 금액. 환불이 끝났으면 실제로 돌려준 금액
 * @param reason          요청할 때 적지 않았으면 null
 * @param rejectionReason 거절됐을 때만 있다
 * @param completedAt     환불이 끝났을 때만 있다
 */
public record CancellationView(CancellationStatus status, long refund, String reason, String rejectionReason,
                               Instant requestedAt, Instant completedAt) {

    static CancellationView of(BookingCancellation cancellation) {
        return new CancellationView(cancellation.getStatus(), cancellation.getRefundAmount(), cancellation.getReason(),
                cancellation.getRejectionReason(), cancellation.getRequestedAt(), cancellation.getCompletedAt());
    }
}
