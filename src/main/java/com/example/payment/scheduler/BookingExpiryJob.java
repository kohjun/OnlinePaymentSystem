package com.example.payment.scheduler;

import com.example.payment.application.service.booking.BookingService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** v1 예약의 기한이 지난 선점을 풀고, 보관 기간이 끝난 멱등키를 지운다. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.booking.expiry.enabled", havingValue = "true", matchIfMissing = true)
public class BookingExpiryJob {

    private final BookingService bookings;

    @Scheduled(fixedDelayString = "${app.booking.expiry.fixed-delay-ms:5000}")
    public void releaseLapsedHolds() {
        bookings.expireLapsed();
    }

    @Scheduled(fixedDelayString = "${app.booking.expiry.idempotency-key-purge-delay-ms:3600000}")
    public void deleteExpiredIdempotencyKeys() {
        bookings.deleteExpiredIdempotencyKeys();
    }
}
