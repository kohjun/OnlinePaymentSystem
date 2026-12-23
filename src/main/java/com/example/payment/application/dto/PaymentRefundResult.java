package com.example.payment.application.dto;

public record PaymentRefundResult(Status status, PaymentGatewayResult payment, String message) {
    /** 환불 계좌를 고치면 다시 시도할 수 있는 실패. 실패 사유가 이 값으로 시작한다. */
    public static final String ACCOUNT_REJECTED = "REFUND_ACCOUNT_REJECTED";
    public static final String ACCOUNT_REQUIRED = "REFUND_ACCOUNT_REQUIRED";

    public enum Status { SUCCEEDED, FAILED, UNKNOWN }

    public static boolean isAccountProblem(String failureReason) {
        return failureReason != null
                && (failureReason.startsWith(ACCOUNT_REJECTED) || failureReason.startsWith(ACCOUNT_REQUIRED));
    }

    public static PaymentRefundResult unknown(String message) {
        return new PaymentRefundResult(Status.UNKNOWN, null, message);
    }
}
