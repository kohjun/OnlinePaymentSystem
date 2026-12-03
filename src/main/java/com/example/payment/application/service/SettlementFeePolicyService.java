package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutScheduleType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;

@Service
public class SettlementFeePolicyService {

    public static final String POLICY_VERSION = "V2_2026_KR";
    private static final BigDecimal DEFAULT_PLATFORM_FEE_RATE = new BigDecimal("0.100000");
    private static final BigDecimal VAT_RATE = new BigDecimal("0.100000");
    private static final BigDecimal CARD_PG_RATE = new BigDecimal("0.032000");
    private static final BigDecimal EASY_PAY_PG_RATE = new BigDecimal("0.030000");
    private static final BigDecimal TRANSFER_PG_RATE = new BigDecimal("0.018000");
    private static final BigDecimal VIRTUAL_ACCOUNT_FLAT_FEE = new BigDecimal("400.00");

    private final BigDecimal platformFeeRate;
    private final int scheduledDelayDays;

    public SettlementFeePolicyService(
            @Value("${app.payout.platform-fee-rate:0.100000}") BigDecimal platformFeeRate,
            @Value("${app.payout.scheduled-delay-days:1}") int scheduledDelayDays
    ) {
        this.platformFeeRate = platformFeeRate != null ? platformFeeRate : DEFAULT_PLATFORM_FEE_RATE;
        this.scheduledDelayDays = Math.max(0, scheduledDelayDays);
    }

    public FeeBreakdown calculate(BigDecimal grossAmount, String paymentMethod) {
        if (paymentMethod == null || paymentMethod.isBlank()) {
            BigDecimal gross = grossAmount == null ? BigDecimal.ZERO : grossAmount;
            BigDecimal platformFee = gross.multiply(platformFeeRate).setScale(2, RoundingMode.HALF_UP);
            BigDecimal net = gross.subtract(platformFee);
            return new FeeBreakdown(
                    gross,
                    null,
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    platformFee,
                    platformFeeRate,
                    BigDecimal.ZERO,
                    net,
                    POLICY_VERSION
            );
        }
        BigDecimal gross = grossAmount == null ? BigDecimal.ZERO : grossAmount.setScale(2, RoundingMode.HALF_UP);
        BigDecimal platformFee = gross.multiply(platformFeeRate).setScale(2, RoundingMode.HALF_UP);

        String normalized = paymentMethod.trim().toUpperCase();
        BigDecimal pgRate = resolvePgFeeRate(normalized);
        BigDecimal pgFee;
        if ("VIRTUAL_ACCOUNT".equals(normalized)) {
            pgFee = gross.compareTo(VIRTUAL_ACCOUNT_FLAT_FEE) >= 0 ? VIRTUAL_ACCOUNT_FLAT_FEE : gross;
        } else {
            pgFee = gross.multiply(pgRate).setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal feeVat = pgFee.add(platformFee).multiply(VAT_RATE).setScale(2, RoundingMode.HALF_UP);
        BigDecimal net = gross.subtract(pgFee).subtract(platformFee).subtract(feeVat).max(BigDecimal.ZERO);
        return new FeeBreakdown(
                gross,
                normalized,
                pgFee,
                pgRate,
                platformFee,
                platformFeeRate,
                feeVat,
                net,
                POLICY_VERSION
        );
    }

    public BigDecimal resolvePgFeeRate(String normalizedMethod) {
        if (normalizedMethod == null) {
            return BigDecimal.ZERO;
        }
        return switch (normalizedMethod) {
            case "CREDIT_CARD", "DEBIT_CARD" -> CARD_PG_RATE;
            case "BANK_TRANSFER" -> TRANSFER_PG_RATE;
            case "VIRTUAL_ACCOUNT" -> BigDecimal.ZERO;
            case "TOSS_PAY", "KAKAO_PAY", "NAVER_PAY", "MOBILE_PAY" -> EASY_PAY_PG_RATE;
            default -> BigDecimal.ZERO;
        };
    }

    public LocalDate defaultScheduledPayoutDate(PayoutScheduleType scheduleType) {
        if (scheduleType == PayoutScheduleType.EXPRESS) {
            return LocalDate.now();
        }
        return LocalDate.now().plusDays(scheduledDelayDays);
    }

    public record FeeBreakdown(
            BigDecimal grossAmount,
            String paymentMethod,
            BigDecimal pgFee,
            BigDecimal pgFeeRate,
            BigDecimal platformFee,
            BigDecimal platformFeeRate,
            BigDecimal feeVat,
            BigDecimal netAmount,
            String policyVersion
    ) {
    }
}
