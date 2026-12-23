package com.example.payment.application.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PaymentRefundRequest {
    private String transactionId;
    private String idempotencyKey;
    private BigDecimal amount;
    private String currency;
    private String reason;
    /** 입금된 가상계좌를 취소할 때 돈을 돌려받을 구매자 계좌. 다른 결제수단은 null이다. */
    @lombok.ToString.Exclude
    private RefundReceiveAccount refundReceiveAccount;
}
