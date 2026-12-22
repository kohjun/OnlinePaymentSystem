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
            BigDecimal platformFee = toWholeWon(gross.multiply(platformFeeRate));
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

        String normalized = paymentMethod.trim().toUpperCase();
        BigDecimal pgRate = resolvePgFeeRate(normalized);
        BigDecimal pgFee;
        if ("VIRTUAL_ACCOUNT".equals(normalized)) {
            pgFee = gross.compareTo(VIRTUAL_ACCOUNT_FLAT_FEE) >= 0 ? VIRTUAL_ACCOUNT_FLAT_FEE : gross;
        } else {
            pgFee = toWholeWon(gross.multiply(pgRate));
        }
        // 정액 수수료가 붙는 소액 주문도 판매 금액 = 수수료 + 정산액이 되도록 남은 금액까지만 공제한다.
        BigDecimal platformFee = toWholeWon(gross.multiply(platformFeeRate)).min(gross.subtract(pgFee));
        BigDecimal feeVat = toWholeWon(pgFee.add(platformFee).multiply(VAT_RATE))
                .min(gross.subtract(pgFee).subtract(platformFee));
        BigDecimal net = gross.subtract(pgFee).subtract(platformFee).subtract(feeVat);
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

    /**
     * 원화는 소수 단위가 없어 소수점이 남은 정산액은 송금할 수 없다. 수수료 항목마다
     * 원 단위로 반올림(HALF_UP)하고, 정산액은 판매 금액에서 그 합을 뺀 나머지로 정한다.
     */
    private static BigDecimal toWholeWon(BigDecimal amount) {
        return amount.setScale(0, RoundingMode.HALF_UP).setScale(2);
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
