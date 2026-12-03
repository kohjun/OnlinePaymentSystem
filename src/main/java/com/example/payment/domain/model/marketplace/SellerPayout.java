package com.example.payment.domain.model.marketplace;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "seller_payouts")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SellerPayout {
    @Id
    @Column(name = "payout_id")
    private String payoutId;

    @Column(name = "seller_id", nullable = false)
    private String sellerId;

    @Column(name = "source_type", nullable = false)
    private String sourceType;

    @Column(name = "source_id", nullable = false)
    private String sourceId;

    @Column(name = "gross_amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal grossAmount;

    @Column(name = "platform_fee", nullable = false, precision = 19, scale = 2)
    private BigDecimal platformFee;

    @Column(name = "net_amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal netAmount;

    @Column(name = "payment_method", length = 40)
    private String paymentMethod;

    @Builder.Default
    @Column(name = "pg_fee", nullable = false, precision = 19, scale = 2)
    private BigDecimal pgFee = BigDecimal.ZERO;

    @Builder.Default
    @Column(name = "pg_fee_rate", nullable = false, precision = 8, scale = 6)
    private BigDecimal pgFeeRate = BigDecimal.ZERO;

    @Builder.Default
    @Column(name = "platform_fee_rate", nullable = false, precision = 8, scale = 6)
    private BigDecimal platformFeeRate = new BigDecimal("0.100000");

    @Builder.Default
    @Column(name = "fee_vat", nullable = false, precision = 19, scale = 2)
    private BigDecimal feeVat = BigDecimal.ZERO;

    @Builder.Default
    @Column(name = "fee_policy_version", nullable = false, length = 40)
    private String feePolicyVersion = "V2_2026_KR";

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "schedule_type", nullable = false, length = 20)
    private PayoutScheduleType scheduleType = PayoutScheduleType.SCHEDULED;

    @Column(name = "scheduled_payout_date")
    private java.time.LocalDate scheduledPayoutDate;

    @Column(name = "statement_id", length = 100)
    private String statementId;

    @Column(name = "auto_confirm_at")
    private LocalDateTime autoConfirmAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SellerPayoutStatus status;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "released_at")
    private LocalDateTime releasedAt;
}
