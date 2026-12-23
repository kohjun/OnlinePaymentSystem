/**
 * PG 게이트웨이 결과 DTO
 */
package com.example.payment.application.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.time.LocalDateTime;
import java.math.BigDecimal;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class PaymentGatewayResult {
    private boolean success;
    private String gatewayStatus;
    private String transactionId;
    private String approvalNumber;
    private String errorCode;
    private String errorMessage;
    private BigDecimal processedAmount;
    private String currency;
    private LocalDateTime processedAt;
    private String gatewayName; // "TOSS", "KAKAO_PAY", "NAVER_PAY" 등
    private String orderId;
    private BigDecimal balanceAmount;
    private java.util.List<ProviderCancellation> cancellations;
    private String virtualAccountBank;
    private String virtualAccountNumber;
    private LocalDateTime virtualAccountDueDate;
    private String depositorName;
    /** 구매자가 결제창에서 실제로 고른 결제수단. 제공자가 알려 주지 않으면 null이다. */
    private String paymentMethod;
    /** 돈이 실제로 승인된 시각. 가상계좌는 입금 전이면 null이다. */
    private LocalDateTime approvedAt;

    public enum Observation { APPROVED, WAITING_FOR_DEPOSIT, REJECTED, UNKNOWN, REFUNDED, PARTIALLY_REFUNDED }

    public Observation observation() {
        if (gatewayStatus == null) return Observation.UNKNOWN;
        return switch (gatewayStatus) {
            case "APPROVED", "COMPLETED" -> success ? Observation.APPROVED : Observation.UNKNOWN;
            case "WAITING_FOR_DEPOSIT" -> Observation.WAITING_FOR_DEPOSIT;
            case "FAILED" -> Observation.REJECTED;
            case "REFUNDED" -> Observation.REFUNDED;
            case "PARTIALLY_REFUNDED" -> Observation.PARTIALLY_REFUNDED;
            default -> Observation.UNKNOWN;
        };
    }

    /** 가상계좌로 만든 결제인지. 직렬화되지 않도록 is/get으로 시작하지 않는다. */
    public boolean usesVirtualAccount() {
        return "VIRTUAL_ACCOUNT".equals(paymentMethod)
                || (virtualAccountNumber != null && !virtualAccountNumber.isBlank());
    }

    /** 입금된 적이 없는 가상계좌를 취소한 결과인지. 받은 돈이 없으므로 환불이 아니다. */
    public boolean cancelledBeforeDeposit() {
        return observation() == Observation.REFUNDED && usesVirtualAccount() && approvedAt == null;
    }

    public record ProviderCancellation(String transactionKey, BigDecimal amount, String status) {}

    public static PaymentGatewayResult unknown(String message) {
        return PaymentGatewayResult.builder().gatewayStatus("UNKNOWN").errorMessage(message).build();
    }

    /**
     * 성공 결과 생성
     */
    public static PaymentGatewayResult success(String transactionId, String approvalNumber,
                                               BigDecimal amount, String currency) {
        return PaymentGatewayResult.builder()
                .success(true)
                .gatewayStatus("APPROVED")
                .transactionId(transactionId)
                .approvalNumber(approvalNumber)
                .processedAmount(amount)
                .currency(currency)
                .processedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 실패 결과 생성
     */
    public static PaymentGatewayResult failure(String errorCode, String errorMessage) {
        return PaymentGatewayResult.builder()
                .success(false)
                .gatewayStatus("FAILED")
                .errorCode(errorCode)
                .errorMessage(errorMessage)
                .processedAt(LocalDateTime.now())
                .build();
    }
}
