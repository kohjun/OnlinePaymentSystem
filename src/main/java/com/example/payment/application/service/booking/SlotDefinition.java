package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.SlotSalesStatus;

import java.time.Instant;

/** 형식 검사를 통과한 정원제 시간 내용. 지정 좌석은 아직 받지 않으므로 좌석 방식이 없다. */
public record SlotDefinition(
        String offeringId,
        Instant startsAt,
        Instant endsAt,
        String timeZone,
        SlotSalesStatus salesStatus,
        int capacity,
        long unitPrice,
        int maxQuantityPerBooking,
        Instant salesEndAt,
        Instant refundableUntil
) {
}
