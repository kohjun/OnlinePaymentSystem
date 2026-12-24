package com.example.payment.application.service.booking;

/** @param replayed 새로 만들지 않고 이미 있던 예약을 돌려줬으면 true */
public record CreatedBooking(BookingView booking, boolean replayed) {
}
