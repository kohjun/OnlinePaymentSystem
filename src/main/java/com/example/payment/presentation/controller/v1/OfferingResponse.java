package com.example.payment.presentation.controller.v1;

import com.example.payment.domain.model.booking.BookableOffering;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
record OfferingResponse(String offeringId, String title, String description) {

    static OfferingResponse of(BookableOffering offering) {
        return new OfferingResponse(offering.getOfferingId(), offering.getTitle(), offering.getDescription());
    }
}
