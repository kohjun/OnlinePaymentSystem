package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.repository.BookingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.function.Consumer;

/**
 * 결제가 시작되거나 끝난 것을 예약에 적는다. 결제 코드의 트랜잭션 안에서 불러 결제와 예약이 함께 저장되거나 함께 취소된다.
 *
 * 마켓 결제도 같은 결제 코드를 지난다. 예약의 재고 선점이 아니면 아무것도 하지 않는다. 잠그는 순서는
 * {@link BookingWriter}와 같으므로 선점을 잠그기 전에 부른다.
 */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class BookingPaymentWriter {

    private final BookingRepository bookings;

    /** 고객이 결제창에서 인증을 마쳤다. 이때부터 결제 결과가 나올 때까지 예약은 만료되지 않는다. */
    public void start(String holdId) {
        update(holdId, booking -> {
            if (booking.getStatus() == BookingStatus.AWAITING_PAYMENT) {
                booking.startPayment(BookingWriter.now());
            }
        });
    }

    /** @throws IllegalStateException 결제 중인 예약이 아닐 때. 결제 코드가 승인된 금액을 환불한다. */
    public void confirm(String holdId) {
        update(holdId, booking -> {
            if (booking.getStatus() != BookingStatus.PAYMENT_PROCESSING) {
                throw new IllegalStateException(
                        "BOOKING_NOT_PAYABLE: " + booking.getBookingId() + " is " + booking.getStatus());
            }
            booking.confirm(BookingWriter.now());
        });
    }

    /** 승인된 금액이 있었다면 환불까지 끝난 뒤에 부른다. */
    public void fail(String holdId) {
        update(holdId, booking -> {
            // 주문 완료를 저장하고도 응답을 못 받은 결제는 환불된다. 그때는 확정한 예약도 되돌린다.
            if (booking.getStatus() == BookingStatus.PAYMENT_PROCESSING
                    || booking.getStatus() == BookingStatus.CONFIRMED) {
                booking.failPayment(BookingWriter.now());
            }
        });
    }

    private void update(String holdId, Consumer<Booking> change) {
        if (holdId != null) {
            bookings.findForUpdate(holdId).ifPresent(change);
        }
    }
}
