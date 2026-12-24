package com.example.payment.presentation.controller.v1;

record CancellationInput(Money expectedRefund, String reason) {

    private static final int MAX_REASON_LENGTH = 200;

    /** @throws com.example.payment.application.service.booking.ApiProblemException 잘못된 필드가 있을 때 */
    CancellationInput validated() {
        FieldErrors errors = new FieldErrors();
        if (errors.required("expectedRefund", expectedRefund) != null) {
            errors.krw("expectedRefund", expectedRefund, Long.MAX_VALUE);
        }
        errors.nonBlankText("reason", reason, MAX_REASON_LENGTH);
        errors.throwIfAny();
        return this;
    }

    record Rejection(String reason) {

        Rejection validated() {
            FieldErrors errors = new FieldErrors();
            errors.nonBlankText("reason", errors.required("reason", reason), MAX_REASON_LENGTH);
            errors.throwIfAny();
            return this;
        }
    }
}
