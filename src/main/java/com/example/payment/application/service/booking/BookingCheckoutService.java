package com.example.payment.application.service.booking;

import com.example.payment.application.service.AmountMismatchException;
import com.example.payment.application.service.TossPaymentIntentService;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.repository.BookingRepository;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.presentation.dto.request.TossPaymentConfirmRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/** 고객이 결제 페이지에서 하는 일. 로그인이 없고 결제 링크의 비밀값을 아는 것이 권한이다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookingCheckoutService {

    private final BookingRepository bookings;
    private final BookingWriter writer;
    private final TossPaymentIntentService payments;
    private final TossPaymentsProperties tossProperties;

    /** 토스 결제창을 여는 데 필요한 값. */
    public record PaymentWindow(String clientKey, String orderId, String orderName, long amount) {
    }

    public BookingView get(String checkoutToken) {
        return BookingView.of(find(checkoutToken), Instant.now());
    }

    /** @return 결제할 금액이 없어 바로 확정했으면 null */
    public PaymentWindow enterContact(String checkoutToken, String name, String phone) {
        TossPaymentIntent payment = writer.enterContact(checkoutToken, name, phone);
        return payment == null ? null : new PaymentWindow(tossProperties.getClientKey(), payment.getOrderId(),
                payment.getOrderName(), payment.getAmount().longValueExact());
    }

    /**
     * 고객이 결제창에서 인증한 결제를 승인한다. 여러 번 불러도 한 번만 승인한다. 결과를 모르면 PAYMENT_PROCESSING을
     * 돌려주며, 복구 작업이 같은 결제를 이어서 끝낸다.
     */
    public BookingView confirmPayment(String checkoutToken, String paymentKey, String orderId, long amount) {
        Booking booking = find(checkoutToken);
        if (booking.getStatus() == BookingStatus.AWAITING_PAYMENT && booking.getPaymentIntentId() != null) {
            try {
                payments.confirm(TossPaymentConfirmRequest.builder()
                        .intentId(booking.getPaymentIntentId()).paymentKey(paymentKey)
                        .orderId(orderId).amount(BigDecimal.valueOf(amount)).build());
            } catch (RuntimeException failure) {
                if (find(checkoutToken).getStatus() == BookingStatus.AWAITING_PAYMENT) {
                    throw notApproved(booking, failure);
                }
                log.warn("Booking payment outcome is unknown: bookingId={}", booking.getBookingId(), failure);
            }
        }
        return get(checkoutToken);
    }

    /** 예약이 아직 결제를 기다리면 승인을 요청하기 전에 멈춘 것이라 돈이 빠져나가지 않았다. */
    private RuntimeException notApproved(Booking booking, RuntimeException failure) {
        if (booking.isLapsedAt(Instant.now())) {
            return BookingWriter.expired(booking);
        }
        if (failure instanceof IllegalArgumentException || failure instanceof AmountMismatchException) {
            log.warn("Booking payment rejected: bookingId={}, reason={}", booking.getBookingId(), failure.getMessage());
            return new ApiProblemException(ApiErrorCode.VALIDATION_FAILED,
                    "결제 정보가 예약과 달라 승인하지 않았습니다. 결제된 금액은 없습니다.",
                    Map.of("errors", Map.of("paymentKey", "이 예약의 결제 정보가 아닙니다.")));
        }
        return failure;
    }

    private Booking find(String checkoutToken) {
        return bookings.findByCheckoutToken(checkoutToken).orElseThrow(BookingWriter::linkNotFound);
    }
}
