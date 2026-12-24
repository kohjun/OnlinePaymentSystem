package com.example.payment.application.service.booking;

import com.example.payment.application.service.InventoryRestorationService;
import com.example.payment.application.service.RefundCoordinator.RefundOutcome;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingCancellation;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
import com.example.payment.domain.repository.BookingCancellationRepository;
import com.example.payment.domain.repository.BookingRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.ProviderCancellationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 확정된 예약의 취소를 적는다. 메서드 하나가 트랜잭션 하나이고 예약 행부터 잠그므로, 같은 예약의 요청, 승인, 거절,
 * 환불 완료는 차례로 처리된다. 결제사는 부르지 않는다.
 */
@Service
@RequiredArgsConstructor
class BookingCancellationWriter {

    /** 환불 결과를 아직 모르는 응답. */
    private static final Set<String> UNSETTLED = Set.of("REFUND_PROCESSING", "REFUND_UNKNOWN");

    private final BookingRepository bookings;
    private final BookingCancellationRepository cancellations;
    private final PaymentRecordRepository payments;
    private final ProviderCancellationRepository providerCancellations;
    private final OrderRecordRepository orders;
    private final InventoryRestorationService inventory;

    /** 사업자가 승인해 결제사에 요청할 환불. */
    record ApprovedRefund(String bookingId, String cancellationId, PaymentRecord payment, String idempotencyKey) {
    }

    /**
     * 취소 요청을 만든다. 승인 권한이 있는 키의 요청은 바로 승인된 것으로 본다. 진행 중이거나 끝난 취소가 있으면
     * 아무것도 바꾸지 않는다.
     *
     * @return 이번 호출로 시작할 환불. 승인을 기다리거나 돈이 움직이지 않으면 비어 있다
     */
    @Transactional
    Optional<ApprovedRefund> request(BookingCaller caller, String bookingId, long expectedRefund, String reason) {
        Booking booking = lock(caller, bookingId);
        BookingCancellation current = booking.getCancellation();
        if (current != null && (current.getStatus().isPending()
                || current.getStatus() == CancellationStatus.COMPLETED)) {
            return Optional.empty();
        }
        if (booking.getStatus() != BookingStatus.CONFIRMED) {
            throw BookingWriter.invalidState(booking, "확정된 예약만 취소할 수 있습니다. 결제 전이라면 선점을 해제하세요.");
        }
        PaymentRecord payment = booking.isFree() ? null : payment(booking);
        Instant now = BookingWriter.now();
        if (payment != null && "REFUNDED".equals(payment.getStatus())) {
            // 취소 API 밖에서 이미 환불했고 예약에만 아직 반영되지 않았다.
            cancelRefundedBooking(booking, now);
            return Optional.empty();
        }
        if (!caller.approvesCancellations()) {
            requireWithinWindow(booking, now);
        }
        long refund = payment == null ? 0 : payment.getAmount()
                .subtract(providerCancellations.sumByPaymentId(payment.getPaymentId())).longValueExact();
        if (expectedRefund != refund) {
            throw new ApiProblemException(ApiErrorCode.REFUND_AMOUNT_CHANGED,
                    "안내한 환불액과 실제 환불액이 다릅니다. 실제 환불액은 " + refund + "원입니다.",
                    Map.of("actualRefund", Map.of("amount", refund, "currency", "KRW")));
        }
        booking.requestCancellation(cancellations.save(BookingCancellation.builder()
                .cancellationId(newCancellationId()).bookingId(bookingId)
                .status(CancellationStatus.AWAITING_APPROVAL).refundAmount(refund).reason(reason)
                .requestedBy(caller.apiKeyId()).requestedAt(now).checkedAt(now).build()), now);
        return caller.approvesCancellations() ? approve(booking, caller, payment, now) : Optional.empty();
    }

    /** @return 이번 호출로 시작할 환불. 이미 승인된 취소이거나 무료 예약이면 비어 있다 */
    @Transactional
    Optional<ApprovedRefund> approve(BookingCaller caller, String bookingId) {
        Booking booking = lock(caller, bookingId);
        return switch (cancellationStatus(booking)) {
            case AWAITING_APPROVAL ->
                    approve(booking, caller, booking.isFree() ? null : payment(booking), BookingWriter.now());
            case PROCESSING, COMPLETED, FAILED -> Optional.empty();
            case REJECTED -> throw BookingWriter.invalidState(booking, "이미 거절한 취소 요청입니다.");
        };
    }

    @Transactional
    void reject(BookingCaller caller, String bookingId, String reason) {
        Booking booking = lock(caller, bookingId);
        switch (cancellationStatus(booking)) {
            case AWAITING_APPROVAL -> booking.rejectCancellation(caller.apiKeyId(), caller.userId(), reason,
                    BookingWriter.now());
            case REJECTED -> {
                // 처음 거절한 사유를 그대로 둔다.
            }
            default -> throw BookingWriter.invalidState(booking, "이미 승인한 취소 요청은 거절할 수 없습니다.");
        }
    }

    /** 승인했지만 아직 끝나지 않은 환불. */
    @Transactional(readOnly = true)
    Optional<ApprovedRefund> unfinishedRefund(String paymentId) {
        return payments.findById(paymentId).flatMap(payment -> bookings.findById(payment.getReservationId())
                .map(Booking::getCancellation)
                .filter(cancellation -> cancellation.getStatus() == CancellationStatus.PROCESSING)
                .map(cancellation -> refund(cancellation, payment)));
    }

    /** @param outcome 결제사가 응답하지 않아 아직 환불을 요청하지 않았으면 null */
    @Transactional
    void finish(ApprovedRefund refund, RefundOutcome outcome) {
        Booking booking = bookings.findForUpdate(refund.bookingId()).orElseThrow();
        BookingCancellation cancellation = booking.getCancellation();
        if (!cancellation.getCancellationId().equals(refund.cancellationId())
                || cancellation.getStatus() != CancellationStatus.PROCESSING) {
            // 웹훅이나 복구 작업이 먼저 끝냈다.
            return;
        }
        Instant now = BookingWriter.now();
        if (outcome == null || UNSETTLED.contains(outcome.code())) {
            cancellation.checked(now);
        } else if (outcome.success()) {
            cancel(booking, outcome.refund() != null
                    ? outcome.refund().getAmount().longValueExact() : cancellation.getRefundAmount(), now);
        } else {
            booking.failCancellation(now);
        }
    }

    /** 취소 API 밖에서 모두 환불한 예약을 취소로 끝낸다. 예약의 결제가 아니거나 환불되지 않았으면 아무것도 하지 않는다. */
    @Transactional
    void cancelIfRefunded(String paymentId) {
        payments.findById(paymentId)
                .filter(payment -> "REFUNDED".equals(payment.getStatus()))
                .flatMap(payment -> bookings.findForUpdate(payment.getReservationId()))
                .filter(booking -> booking.getStatus() == BookingStatus.CONFIRMED)
                .ifPresent(booking -> cancelRefundedBooking(booking, BookingWriter.now()));
    }

    private Optional<ApprovedRefund> approve(Booking booking, BookingCaller caller, PaymentRecord payment, Instant now) {
        booking.approveCancellation(caller.apiKeyId(), caller.userId(), now);
        if (payment == null) {
            cancel(booking, 0, now);
            return Optional.empty();
        }
        return Optional.of(refund(booking.getCancellation(), payment));
    }

    private void cancelRefundedBooking(Booking booking, Instant now) {
        BookingCancellation current = booking.getCancellation();
        if (current == null || !current.getStatus().isPending()) {
            // 요청이 없었거나 거절 또는 실패로 끝난 요청이다. 취소된 예약에는 끝난 취소가 항상 있도록 새로 남긴다.
            booking.requestCancellation(cancellations.save(BookingCancellation.builder()
                    .cancellationId(newCancellationId()).bookingId(booking.getBookingId())
                    .status(CancellationStatus.COMPLETED).refundAmount(booking.getTotalPrice())
                    .requestedAt(now).completedAt(now).checkedAt(now).build()), now);
        }
        cancel(booking, booking.getCancellation().getRefundAmount(), now);
    }

    /** 자리를 돌려놓고 예약을 끝낸다. 돈을 모두 돌려준 뒤에만 부른다. */
    private void cancel(Booking booking, long refunded, Instant now) {
        String bookingId = booking.getBookingId();
        inventory.restoreConfirmedReservation(bookingId, "booking-cancel-" + bookingId);
        orders.findByReservationId(bookingId).ifPresent(order -> {
            order.setStatus("REFUNDED");
            orders.save(order);
        });
        booking.cancel(refunded, now);
    }

    private Booking lock(BookingCaller caller, String bookingId) {
        return bookings.findForUpdate(bookingId).filter(caller::canSee).orElseThrow(BookingWriter::notFound);
    }

    private PaymentRecord payment(Booking booking) {
        return payments.findByReservationId(booking.getBookingId())
                .orElseThrow(() -> new IllegalStateException("BOOKING_PAYMENT_NOT_FOUND: " + booking.getBookingId()));
    }

    private static ApprovedRefund refund(BookingCancellation cancellation, PaymentRecord payment) {
        return new ApprovedRefund(cancellation.getBookingId(), cancellation.getCancellationId(), payment,
                cancellation.refundKey());
    }

    private static CancellationStatus cancellationStatus(Booking booking) {
        if (booking.getCancellation() == null) {
            throw BookingWriter.invalidState(booking, "취소 요청이 없는 예약입니다.");
        }
        return booking.getCancellation().getStatus();
    }

    private static void requireWithinWindow(Booking booking, Instant now) {
        Instant deadline = booking.getRefundableUntil();
        if (deadline == null || now.isAfter(deadline)) {
            throw new ApiProblemException(ApiErrorCode.CANCELLATION_WINDOW_CLOSED,
                    deadline == null ? "고객이 취소할 수 없는 예약입니다." : "취소 기한이 지났습니다.",
                    Map.of("nextAction", NextAction.contactMerchant("취소하려면 예약한 곳에 직접 문의해야 합니다.")));
        }
    }

    private static String newCancellationId() {
        return "BKCAN-" + UUID.randomUUID();
    }
}
