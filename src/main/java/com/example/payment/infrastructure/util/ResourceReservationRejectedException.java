package com.example.payment.infrastructure.util;

/** Redis 스크립트가 끝까지 실행돼 돌려준 확정 오류. 다시 보내도 결과가 같으므로 운영자가 검토해야 한다. */
public class ResourceReservationRejectedException extends ResourceReservationInfrastructureException {

    public ResourceReservationRejectedException(String message) {
        super(message);
    }
}
