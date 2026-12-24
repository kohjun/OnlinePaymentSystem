package com.example.payment.presentation.controller.v1;

/** 토스 결제창이 성공 주소에 붙여 돌려준 값. */
record CheckoutConfirmInput(String paymentKey, String orderId, Long amount) {

    private static final int MAX_LENGTH = 200;

    CheckoutConfirmInput validated() {
        FieldErrors errors = new FieldErrors();
        errors.nonBlankText("paymentKey", errors.required("paymentKey", paymentKey), MAX_LENGTH);
        errors.nonBlankText("orderId", errors.required("orderId", orderId), MAX_LENGTH);
        errors.range("amount", errors.required("amount", amount), 0, Long.MAX_VALUE);
        errors.throwIfAny();
        return this;
    }
}
