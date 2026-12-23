package com.example.payment.presentation.controller.v1;

import java.util.regex.Pattern;

record CheckoutContactInput(String name, String phone) {

    private static final int MAX_NAME_LENGTH = 50;
    private static final Pattern PHONE = Pattern.compile("\\+?[0-9][0-9 -]{7,17}[0-9]");

    /** 앞뒤 공백을 뺀 값을 돌려준다. */
    CheckoutContactInput validated() {
        FieldErrors errors = new FieldErrors();
        String trimmedName = errors.nonBlankText("name", trim(errors.required("name", name)), MAX_NAME_LENGTH);
        String trimmedPhone = trim(errors.required("phone", phone));
        if (trimmedPhone != null && !PHONE.matcher(trimmedPhone).matches()) {
            errors.add("phone", "연락 가능한 전화번호를 숫자로 입력하세요. 예: 010-1234-5678");
        }
        errors.throwIfAny();
        return new CheckoutContactInput(trimmedName, trimmedPhone);
    }

    private static String trim(String value) {
        return value != null ? value.strip() : null;
    }
}
