package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingService.BookingPage;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** @param nextCursor 다음 페이지가 있을 때만 있다 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record BookingPageResponse(List<BookingResponse> items, String nextCursor) {

    static BookingPageResponse of(BookingPage page) {
        return new BookingPageResponse(page.items().stream().map(BookingResponse::of).toList(),
                page.next() != null ? page.next().encode() : null);
    }
}
