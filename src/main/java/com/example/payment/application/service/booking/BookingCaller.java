package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;

/**
 * 예약 API를 부른 쪽. 값은 API 키에서만 나온다.
 *
 * @param ownBookingsOnly       자기가 만든 예약만 다룰 수 있으면 true. 볼 수 없는 예약은 없는 것과 같게 응답한다.
 * @param approvesCancellations 취소를 승인할 수 있으면 true. 이 키가 요청한 취소는 승인을 기다리지 않는다.
 * @param unpaidBookingLimit    이 키로 동시에 잡아 둘 수 있는 결제 전 예약 수
 */
public record BookingCaller(String tenantId, String apiKeyId, boolean ownBookingsOnly, boolean approvesCancellations,
                            int unpaidBookingLimit) {

    public BookingCaller withoutApproval() {
        return new BookingCaller(tenantId, apiKeyId, ownBookingsOnly, false, unpaidBookingLimit);
    }

    boolean canSee(Booking booking) {
        return booking.getTenantId().equals(tenantId)
                && (!ownBookingsOnly || booking.getApiKeyId().equals(apiKeyId));
    }
}
