package com.example.payment.presentation.dto.response;

import com.example.payment.domain.model.marketplace.PayoutScheduleType;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@Builder
public class SellerPayoutResponse {

    private String payoutId;
    private String sellerId;
    private String sourceType;
    private String sourceId;
    private String paymentMethod;
    private BigDecimal grossAmount;
    private BigDecimal pgFee;
    private BigDecimal pgFeeRate;
    private BigDecimal platformFee;
    private BigDecimal platformFeeRate;
    private BigDecimal feeVat;
    private BigDecimal netAmount;
    private String feePolicyVersion;
    private PayoutScheduleType scheduleType;
    private LocalDate scheduledPayoutDate;
    private String statementId;
    private SellerPayoutStatus status;
    private PayoutTransferStatus transferStatus;
    private String providerTransferId;
    private String providerStatus;
    private String transferFailureReason;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime transferCompletedAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime createdAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime releasedAt;
}
