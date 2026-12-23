package com.example.payment.domain.model.booking;

/** 확정된 예약의 취소 상태. 뜻은 docs/api/v1/openapi.yaml의 CancellationStatus와 같다. */
public enum CancellationStatus {
    AWAITING_APPROVAL,
    PROCESSING,
    COMPLETED,
    REJECTED,
    FAILED
}
