package com.example.payment.presentation.controller.v1;

/** @param amount 최소 단위 정수. 원화는 1이 1원이다 */
record Money(Long amount, String currency) {

    static final String KRW = "KRW";

    static Money krw(long amount) {
        return new Money(amount, KRW);
    }
}
