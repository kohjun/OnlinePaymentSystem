package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.SlotDefinition;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.domain.model.booking.SlotSeating;

import java.time.Instant;
import java.util.List;

record SlotInput(
        String offeringId,
        String startsAt,
        String endsAt,
        String timeZone,
        SlotSalesStatus status,
        SlotSeating seating,
        Integer capacity,
        List<UnitInput> units,
        Money unitPrice,
        Integer maxQuantityPerBooking,
        String salesEndAt,
        String refundableUntil
) {

    private static final int MAX_CAPACITY = 10_000;
    /** 엔진의 가격 칸이 담을 수 있는 원 단위 최댓값. */
    private static final long MAX_UNIT_PRICE = 99_999_999;
    private static final int MAX_QUANTITY_PER_BOOKING = 100;
    private static final int DEFAULT_QUANTITY_PER_BOOKING = 4;

    record UnitInput(String unitId, String label) {
    }

    SlotDefinition toDefinition(FieldErrors errors) {
        errors.externalId("offeringId", errors.required("offeringId", offeringId));
        Instant start = errors.time("startsAt", errors.required("startsAt", startsAt));
        Instant end = errors.time("endsAt", errors.required("endsAt", endsAt));
        errors.timeZone("timeZone", errors.required("timeZone", timeZone));
        checkSeating(errors);
        Long price = checkPrice(errors);
        errors.range("maxQuantityPerBooking", maxQuantityPerBooking, 1, MAX_QUANTITY_PER_BOOKING);
        Instant salesEnd = salesEndAt != null ? errors.time("salesEndAt", salesEndAt) : start;
        Instant refundDeadline = errors.time("refundableUntil", refundableUntil);
        if (start != null && end != null && !end.isAfter(start)) {
            errors.add("endsAt", "시작 시각보다 뒤여야 합니다.");
        }
        if (salesEnd != null && end != null && salesEnd.isAfter(end)) {
            errors.add("salesEndAt", "종료 시각보다 뒤일 수 없습니다.");
        }
        if (refundDeadline != null && end != null && refundDeadline.isAfter(end)) {
            errors.add("refundableUntil", "종료 시각보다 뒤일 수 없습니다.");
        }
        errors.throwIfAny();
        return new SlotDefinition(offeringId, start, end, timeZone,
                status != null ? status : SlotSalesStatus.OPEN, capacity, price,
                maxQuantityPerBooking != null ? maxQuantityPerBooking : DEFAULT_QUANTITY_PER_BOOKING,
                salesEnd, refundDeadline);
    }

    private void checkSeating(FieldErrors errors) {
        errors.required("seating", seating);
        if (seating == SlotSeating.ASSIGNED) {
            errors.add("seating", "지정 좌석은 아직 지원하지 않습니다. GENERAL로 등록하세요.");
        }
        if (seating == SlotSeating.GENERAL) {
            errors.range("capacity", errors.required("capacity", capacity), 1, MAX_CAPACITY);
            if (units != null) {
                errors.add("units", "GENERAL에는 좌석 목록을 넣을 수 없습니다.");
            }
        }
    }

    private Long checkPrice(FieldErrors errors) {
        if (errors.required("unitPrice", unitPrice) == null) {
            return null;
        }
        if (!Money.KRW.equals(errors.required("unitPrice.currency", unitPrice.currency()))) {
            errors.add("unitPrice.currency", "KRW만 쓸 수 있습니다.");
        }
        return errors.range("unitPrice.amount", errors.required("unitPrice.amount", unitPrice.amount()), 0, MAX_UNIT_PRICE);
    }
}
