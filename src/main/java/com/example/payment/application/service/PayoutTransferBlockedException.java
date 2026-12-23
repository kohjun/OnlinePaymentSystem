package com.example.payment.application.service;

/** 제공자에게 새 송금을 보내지 않고 멈춘 상태. 조건이 풀리거나 운영자가 조치해야 다시 진행된다. */
public class PayoutTransferBlockedException extends IllegalStateException {

    private final String code;

    public PayoutTransferBlockedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
