package com.example.payment.presentation.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TossPaymentIntentResponse {
    private String intentId;
    private String orderId;
    private String orderName;
    private BigDecimal amount;
    private String currency;
    private String customerKey;
    private String clientKey;
    private String successUrl;
    private String failUrl;
    private String status;
    private String paymentMethod;
    private String virtualAccountBank;
    private String virtualAccountNumber;
    private LocalDateTime virtualAccountDueDate;
    private String depositorName;
    /** 결제창에 넘길 가상계좌 입금 기한(시간). 서버는 이보다 긴 기한의 계좌를 받지 않는다. */
    private Integer virtualAccountValidHours;
    private LocalDateTime expiresAt;
}
