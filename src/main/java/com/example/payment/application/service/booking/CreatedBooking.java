package com.example.payment.application.service.booking;

/** @param replayed 같은 멱등키로 이미 만든 예약의 최초 응답이면 true */
public record CreatedBooking(BookingView booking, boolean replayed) {
}
