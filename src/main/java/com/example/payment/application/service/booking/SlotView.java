package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookableSlot;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.domain.model.booking.SlotSeating;
import com.example.payment.domain.repository.BookableSlotRepository.SlotRow;

import java.time.Instant;

/**
 * 조회 시점의 시간.
 *
 * @param status      판매 마감이 지났으면 등록된 값과 관계없이 CLOSED
 * @param salesStatus 사업자가 등록한 값
 */
public record SlotView(
        String slotId,
        String offeringId,
        String title,
        Instant startsAt,
        Instant endsAt,
        String timeZone,
        SlotSalesStatus status,
        SlotSalesStatus salesStatus,
        SlotSeating seating,
        long unitPrice,
        int capacity,
        int availableQuantity,
        int maxQuantityPerBooking,
        Instant salesEndAt,
        Instant refundableUntil,
        Instant updatedAt
) {

    static SlotView of(SlotRow row, Instant now) {
        BookableSlot slot = row.slot();
        boolean open = slot.getSalesStatus() == SlotSalesStatus.OPEN && now.isBefore(slot.getSalesEndAt());
        return new SlotView(slot.getSlotId(), slot.getOfferingId(), row.title(), slot.getStartsAt(), slot.getEndsAt(),
                slot.getTimeZone(), open ? SlotSalesStatus.OPEN : SlotSalesStatus.CLOSED, slot.getSalesStatus(),
                slot.getSeating(), row.unitPrice().longValueExact(), row.capacity(), row.availableQuantity(),
                slot.getMaxQuantityPerBooking(), slot.getSalesEndAt(), slot.getRefundableUntil(), slot.getUpdatedAt());
    }
}
