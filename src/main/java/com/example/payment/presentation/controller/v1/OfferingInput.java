package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.OfferingDefinition;

record OfferingInput(String title, String description) {

    private static final int MAX_TITLE_LENGTH = 100;
    private static final int MAX_DESCRIPTION_LENGTH = 2000;

    OfferingDefinition toDefinition(FieldErrors errors) {
        errors.nonBlankText("title", errors.required("title", title), MAX_TITLE_LENGTH);
        errors.text("description", description, MAX_DESCRIPTION_LENGTH);
        errors.throwIfAny();
        return new OfferingDefinition(title, description);
    }
}
