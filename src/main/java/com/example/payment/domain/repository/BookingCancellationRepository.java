package com.example.payment.domain.repository;

import com.example.payment.domain.model.booking.BookingCancellation;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BookingCancellationRepository extends JpaRepository<BookingCancellation, String> {
}
