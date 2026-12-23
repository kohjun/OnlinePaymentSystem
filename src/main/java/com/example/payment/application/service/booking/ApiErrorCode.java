package com.example.payment.application.service.booking;

import org.springframework.http.HttpStatus;

/** v1 API가 돌려주는 오류. 이름은 docs/api/v1/openapi.yaml의 ErrorCode와 같다. */
public enum ApiErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, false),
    MALFORMED_REQUEST_BODY(HttpStatus.BAD_REQUEST, false),
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, false),
    ACCESS_DENIED(HttpStatus.FORBIDDEN, false),
    OFFERING_NOT_FOUND(HttpStatus.NOT_FOUND, false),
    SLOT_NOT_FOUND(HttpStatus.NOT_FOUND, false),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, false),
    SLOT_HAS_BOOKINGS(HttpStatus.CONFLICT, false),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, true),
    RESERVATION_INFRASTRUCTURE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, true),
    DATABASE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, true);

    private final HttpStatus status;
    private final boolean retryable;

    ApiErrorCode(HttpStatus status, boolean retryable) {
        this.status = status;
        this.retryable = retryable;
    }

    public HttpStatus status() {
        return status;
    }

    public boolean retryable() {
        return retryable;
    }
}
