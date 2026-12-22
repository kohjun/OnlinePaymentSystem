package com.example.payment.infrastructure.util;

/** Redis가 답하지 않은 실패. 요청이 실행됐는지는 알 수 없다. */
public class ResourceReservationUnreachableException extends ResourceReservationInfrastructureException {

    public ResourceReservationUnreachableException(String message, Throwable cause) {
        super(message, cause);
    }
}
