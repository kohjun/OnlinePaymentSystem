package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;

/** 예약 목록 조건. limit을 뺀 나머지는 없으면 null이다. */
public record BookingQuery(String customerReference, String slotId, BookingStatus status,
                           CancellationStatus cancellationStatus, PageCursor cursor, int limit) {
}
