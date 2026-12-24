package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;

/**
 * 예약을 다루는 쪽. API 키이거나, 관리자 화면에서 취소를 결정하는 사람이다. 값은 인증 정보에서만 나온다.
 *
 * @param apiKeyId              사람이면 null
 * @param userId                API 키이면 null
 * @param ownBookingsOnly       자기가 만든 예약만 다룰 수 있으면 true. 볼 수 없는 예약은 없는 것과 같게 응답한다.
 * @param approvesCancellations 취소를 승인할 수 있으면 true. 이 키가 요청한 취소는 승인을 기다리지 않는다.
 * @param unpaidBookingLimit    이 키로 동시에 잡아 둘 수 있는 결제 전 예약 수
 */
public record BookingCaller(String tenantId, String apiKeyId, String userId, boolean ownBookingsOnly,
                            boolean approvesCancellations, int unpaidBookingLimit) {

    /** 고객사의 모든 예약을 보고 취소를 결정하는 사람. 예약을 만들지는 않는다. */
    public static BookingCaller operator(String tenantId, String userId) {
        return new BookingCaller(tenantId, null, userId, false, true, 0);
    }

    public BookingCaller withoutApproval() {
        return new BookingCaller(tenantId, apiKeyId, userId, ownBookingsOnly, false, unpaidBookingLimit);
    }

    boolean canSee(Booking booking) {
        return booking.getTenantId().equals(tenantId)
                && (!ownBookingsOnly || booking.getApiKeyId().equals(apiKeyId));
    }
}
