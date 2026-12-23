package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.SlotView;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.domain.model.booking.SlotSeating;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.ZoneId;

/** 시각은 시간의 {@code timeZone} 오프셋으로 표시한다. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record SlotResponse(
        String slotId,
        String offeringId,
        String title,
        String startsAt,
        String endsAt,
        String timeZone,
        SlotSalesStatus status,
        SlotSeating seating,
        Money unitPrice,
        int availableQuantity,
        int maxQuantityPerBooking,
        String salesEndAt,
        String refundableUntil
) {

    static SlotResponse of(SlotView slot) {
        ZoneId zone = ZoneId.of(slot.timeZone());
        return new SlotResponse(slot.slotId(), slot.offeringId(), slot.title(),
                Times.format(slot.startsAt(), zone), Times.format(slot.endsAt(), zone), slot.timeZone(),
                slot.status(), slot.seating(), Money.krw(slot.unitPrice()),
                slot.availableQuantity(), slot.maxQuantityPerBooking(),
                Times.format(slot.salesEndAt(), zone), Times.format(slot.refundableUntil(), zone));
    }
}
