package com.example.payment.application.service.booking;

import com.example.payment.application.service.RefundCoordinator;
import com.example.payment.application.service.booking.BookingCancellationWriter.ApprovedRefund;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.model.booking.CancellationStatus;
import com.example.payment.domain.repository.BookingRepository;
import com.example.payment.domain.repository.RefundRecordRepository;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 확정된 예약의 취소 요청, 승인, 거절, 환불.
 *
 * 환불은 승인을 저장한 뒤에만 요청한다. 요청하다가 끊기면 예약은 확정된 채 취소만 PROCESSING으로 남고, 환불 복구
 * 작업이 {@link #recover}로 이어서 끝낸다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookingCancellationService {

    /**
     * 결제사에 보내는 취소 사유. 고객이나 에이전트가 적은 사유는 보내지 않는다. 결제사가 받지 않는 글자가 있으면
     * 승인한 환불이 막힌다.
     */
    private static final String PROVIDER_REASON = "예약 취소";
    private static final int RECOVERY_BATCH = 50;

    private final BookingCancellationWriter writer;
    private final BookingService bookings;
    private final BookingRepository bookingRows;
    private final RefundRecordRepository refunds;
    private final RefundCoordinator refundCoordinator;
    private final PaymentGatewayFactory gateways;

    /** @param reason 없으면 null */
    public BookingView request(BookingCaller caller, String bookingId, long expectedRefund, String reason) {
        writer.request(caller, bookingId, expectedRefund, reason).ifPresent(this::startRefund);
        return bookings.get(caller, bookingId);
    }

    public BookingView approve(BookingCaller caller, String bookingId) {
        writer.approve(caller, bookingId).ifPresent(this::startRefund);
        return bookings.get(caller, bookingId);
    }

    public BookingView reject(BookingCaller caller, String bookingId, String reason) {
        writer.reject(caller, bookingId, reason);
        return bookings.get(caller, bookingId);
    }

    /** 사업자의 결정을 기다리는 취소 요청 수 */
    public long countAwaitingApproval(String tenantId) {
        return bookingRows.countByTenantIdAndCancellationStatus(tenantId, CancellationStatus.AWAITING_APPROVAL);
    }

    /** 환불이 끝나지 않았거나 환불이 예약에 반영되지 않은 결제. */
    public Set<String> paymentsToRecover() {
        Set<String> paymentIds = new LinkedHashSet<>(bookingRows.findPaymentsBeingRefunded(Limit.of(RECOVERY_BATCH)));
        paymentIds.addAll(bookingRows.findRefundedPaymentsOfConfirmedBookings(Limit.of(RECOVERY_BATCH)));
        return paymentIds;
    }

    /** 승인한 환불을 이어서 끝낸다. 예약의 결제가 아니면 아무것도 하지 않는다. */
    public void recover(String paymentId) {
        writer.unfinishedRefund(paymentId).ifPresent(this::refund);
        writer.cancelIfRefunded(paymentId);
    }

    /** 승인은 이미 저장됐다. 환불하다가 실패해도 요청한 쪽에는 처리 중이라고 답하고 복구 작업에 맡긴다. */
    private void startRefund(ApprovedRefund refund) {
        try {
            refund(refund);
        } catch (RuntimeException failure) {
            log.warn("Booking refund is left to recovery: bookingId={}", refund.bookingId(), failure);
        }
    }

    private void refund(ApprovedRefund refund) {
        PaymentRecord payment = refund.payment();
        writer.finish(refund, wasRequested(refund) || isReadable(payment)
                ? refundCoordinator.refund(payment.getPaymentId(), refund.idempotencyKey(), PROVIDER_REASON) : null);
    }

    private boolean wasRequested(ApprovedRefund refund) {
        return refunds.findByPaymentIdAndIdempotencyKey(refund.payment().getPaymentId(), refund.idempotencyKey())
                .isPresent();
    }

    /**
     * 환불 기록을 만든 뒤 결제 조회에 실패하면 {@link RefundCoordinator}는 이중 환불을 막으려고 다시 요청하지 않는다.
     * 결제사가 잠깐 멈춘 것만으로 환불이 사람 손을 기다리지 않도록, 조회가 될 때 기록을 만든다.
     */
    private boolean isReadable(PaymentRecord payment) {
        try {
            return switch (gateways.getGateway(payment.getMethod()).getPaymentStatus(payment.getTransactionId())
                    .observation()) {
                case APPROVED, PARTIALLY_REFUNDED, REFUNDED -> true;
                default -> false;
            };
        } catch (RuntimeException unavailable) {
            log.warn("Booking refund waits for the payment lookup: paymentId={}", payment.getPaymentId(), unavailable);
            return false;
        }
    }
}
