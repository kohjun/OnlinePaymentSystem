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
    CANCELLED;

    /** 결제 전이라 기한이 지나면 자리를 반환하는 상태. */
    public boolean expires() {
        return this == HELD || this == AWAITING_PAYMENT;
    }
}
