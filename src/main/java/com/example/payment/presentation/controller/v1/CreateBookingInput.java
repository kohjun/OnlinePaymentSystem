package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingRequest;

import java.util.List;

record CreateBookingInput(
        String slotId,
        Integer quantity,
        List<String> unitIds,
        CustomerInput customer,
        Money expectedTotal,
        Integer holdMinutes
) {

    private static final int MAX_QUANTITY = 100;
    private static final int MIN_HOLD_MINUTES = 5;
    private static final int MAX_HOLD_MINUTES = 30;
    private static final int DEFAULT_HOLD_MINUTES = 10;

    record CustomerInput(String reference) {
    }

    BookingRequest toRequest(FieldErrors errors) {
        String reference = errors.required("customer", customer) != null
                ? errors.customerReference("customer.reference",
                        errors.required("customer.reference", customer.reference()))
                : null;
        Long expected = expectedTotal != null ? errors.krw("expectedTotal", expectedTotal, Long.MAX_VALUE) : null;
        return request(errors, slotId, quantity, unitIds, reference, expected, holdMinutes);
    }

    /** REST와 MCP에서 이름이 같은 필드를 검사하고 요청을 만든다. 이름이 다른 고객과 금액은 부르는 쪽이 먼저 검사한다. */
    static BookingRequest request(FieldErrors errors, String slotId, Integer quantity, List<String> unitIds,
                                  String customerReference, Long expectedTotal, Integer holdMinutes) {
        errors.externalId("slotId", errors.required("slotId", slotId));
        errors.range("quantity", errors.required("quantity", quantity), 1, MAX_QUANTITY);
        if (unitIds != null) {
            errors.add("unitIds", "지정 좌석은 아직 지원하지 않습니다. unitIds를 빼고 보내세요.");
        }
        errors.range("holdMinutes", holdMinutes, MIN_HOLD_MINUTES, MAX_HOLD_MINUTES);
        errors.throwIfAny();
        return new BookingRequest(slotId, quantity, customerReference, expectedTotal,
                holdMinutes != null ? holdMinutes : DEFAULT_HOLD_MINUTES);
    }
}
