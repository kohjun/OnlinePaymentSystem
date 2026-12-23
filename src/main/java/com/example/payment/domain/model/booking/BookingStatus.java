package com.example.payment.domain.model.booking;

/** 예약의 공개 상태. 뜻은 docs/api/v1/openapi.yaml의 BookingStatus와 같다. */
public enum BookingStatus {
    HELD,
    AWAITING_PAYMENT,
    PAYMENT_PROCESSING,
    CONFIRMED,
    PAYMENT_FAILED,
    EXPIRED,
    RELEASED,
    CANCELLED
}
