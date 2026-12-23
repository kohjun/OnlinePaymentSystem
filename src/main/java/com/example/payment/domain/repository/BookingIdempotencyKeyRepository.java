package com.example.payment.domain.repository;

import com.example.payment.domain.model.booking.BookingIdempotencyKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

public interface BookingIdempotencyKeyRepository
        extends JpaRepository<BookingIdempotencyKey, BookingIdempotencyKey.Key> {

    @Modifying
    @Query("DELETE FROM BookingIdempotencyKey k WHERE k.expiresAt <= :now")
    int deleteExpired(@Param("now") Instant now);
}
