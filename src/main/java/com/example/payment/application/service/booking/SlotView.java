package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookableSlot;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.domain.model.booking.SlotSeating;
import com.example.payment.domain.repository.BookableSlotRepository.SlotRow;

import java.time.Instant;

/**
 * 조회 시점의 시간.
 *
 * @param status 판매 마감이 지났으면 등록된 값과 관계없이 CLOSED
 */
public record SlotView(
        String slotId,
        String offeringId,
        String title,
        Instant startsAt,
        Instant endsAt,
        String timeZone,
        SlotSalesStatus status,
        SlotSeating seating,
        long unitPrice,
        int availableQuantity,
        int maxQuantityPerBooking,
        Instant salesEndAt,
        Instant refundableUntil
) {

    static SlotView of(SlotRow row, Instant now) {
        BookableSlot slot = row.slot();
        boolean open = slot.getSalesStatus() == SlotSalesStatus.OPEN && now.isBefore(slot.getSalesEndAt());
        return new SlotView(slot.getSlotId(), slot.getOfferingId(), row.title(), slot.getStartsAt(), slot.getEndsAt(),
                slot.getTimeZone(), open ? SlotSalesStatus.OPEN : SlotSalesStatus.CLOSED, slot.getSeating(),
                row.unitPrice().longValueExact(), row.availableQuantity(), slot.getMaxQuantityPerBooking(),
                slot.getSalesEndAt(), slot.getRefundableUntil());
    }
}
