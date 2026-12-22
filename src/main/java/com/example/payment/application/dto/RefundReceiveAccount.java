package com.example.payment.application.dto;

/** 토스 refundReceiveAccount. 평문 계좌번호가 로그에 남지 않도록 문자열로 바꾸면 가린다. */
public record RefundReceiveAccount(String bankCode, String accountNumber, String holderName) {

    @Override
    public String toString() {
        return "RefundReceiveAccount[bankCode=" + bankCode + "]";
    }
}
