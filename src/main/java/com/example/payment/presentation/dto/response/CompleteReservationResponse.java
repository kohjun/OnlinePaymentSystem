package com.example.payment.presentation.dto.response;

import com.example.payment.presentation.dto.common.BaseResponse;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class CompleteReservationResponse extends BaseResponse {

    private String workflowId;
    private String phase;
    private Integer retryAfterSeconds;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public boolean isTerminal() {
        return java.util.Set.of("SUCCESS", "FAILED", "CANCELLED", "CANCELED").contains(
                getStatus() == null ? "" : getStatus());
    }
    private ReservationInfo reservation;
    private OrderInfo order;
    private PaymentInfo payment;

    @Data
    @SuperBuilder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReservationInfo {
        private String reservationId;
        private String productId;
        private Integer quantity;

        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
        private LocalDateTime expiresAt;
    }

    @Data
    @SuperBuilder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderInfo {
        private String orderId;
        private String customerId;
        private String status;

        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
        private LocalDateTime createdAt;
    }

    @Data
    @SuperBuilder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PaymentInfo {
        private String paymentId;
        private String transactionId;
        private String approvalNumber;
        private BigDecimal amount;
        private String currency;
        private String status;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String paymentMethod;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String virtualAccountBank;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String virtualAccountNumber;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
        private LocalDateTime virtualAccountDueDate;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String depositorName;

        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
        private LocalDateTime processedAt;
    }

    public static CompleteReservationResponse waitingForDeposit(
            String reservationId,
            String orderId,
            String paymentId,
            String transactionId,
            String productId,
            Integer quantity,
            BigDecimal amount,
            String currency,
            String virtualAccountBank,
            String virtualAccountNumber,
            LocalDateTime virtualAccountDueDate,
            String depositorName
    ) {
        return CompleteReservationResponse.builder()
                .reservation(ReservationInfo.builder()
                        .reservationId(reservationId)
                        .productId(productId)
                        .quantity(quantity)
                        .expiresAt(virtualAccountDueDate)
                        .build())
                .order(OrderInfo.builder()
                        .orderId(orderId)
                        .status("WAITING_FOR_DEPOSIT")
                        .createdAt(LocalDateTime.now())
                        .build())
                .payment(PaymentInfo.builder()
                        .paymentId(paymentId)
                        .transactionId(transactionId)
                        .amount(amount)
                        .currency(currency)
                        .status("WAITING_FOR_DEPOSIT")
                        .paymentMethod("VIRTUAL_ACCOUNT")
                        .virtualAccountBank(virtualAccountBank)
                        .virtualAccountNumber(virtualAccountNumber)
                        .virtualAccountDueDate(virtualAccountDueDate)
                        .depositorName(depositorName)
                        .build())
                .status("WAITING_FOR_DEPOSIT")
                .phase("WAITING_FOR_DEPOSIT")
                .retryAfterSeconds(10)
                .message("가상계좌가 발급되었습니다. 기한 내 입금해 주세요.")
                .timestamp(LocalDateTime.now())
                .build();
    }

    public static CompleteReservationResponse success(String reservationId, String orderId,
                                                      String paymentId, String transactionId,
                                                      String productId, Integer quantity,
                                                      BigDecimal amount, String currency) {
        return CompleteReservationResponse.builder()
                .reservation(ReservationInfo.builder()
                        .reservationId(reservationId)
                        .productId(productId)
                        .quantity(quantity)
                        .build())
                .order(OrderInfo.builder()
                        .orderId(orderId)
                        .status("PAID")
                        .createdAt(LocalDateTime.now())
                        .build())
                .payment(PaymentInfo.builder()
                        .paymentId(paymentId)
                        .transactionId(transactionId)
                        .amount(amount)
                        .currency(currency)
                        .status("COMPLETED")
                        .processedAt(LocalDateTime.now())
                        .build())
                .status("SUCCESS")
                .message("Complete reservation finished.")
                .timestamp(LocalDateTime.now())
                .build();
    }

    public static CompleteReservationResponse failed(String message) {
        return CompleteReservationResponse.builder()
                .status("FAILED")
                .message(message)
                .timestamp(LocalDateTime.now())
                .build();
    }
}
