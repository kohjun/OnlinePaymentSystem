package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCatalogService.SlotPage;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** @param nextCursor 다음 페이지가 있을 때만 있다 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record SlotPageResponse(List<SlotResponse> items, String nextCursor) {

    static SlotPageResponse of(SlotPage page) {
        return new SlotPageResponse(page.items().stream().map(SlotResponse::of).toList(),
                page.next() != null ? page.next().encode() : null);
    }
}
