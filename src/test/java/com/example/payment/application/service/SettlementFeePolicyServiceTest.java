package com.example.payment.application.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettlementFeePolicyServiceTest {

    private final SettlementFeePolicyService policy = new SettlementFeePolicyService(new BigDecimal("0.100000"), 1);

    @Test
    void cardFeesAreRoundedHalfUpToWholeWon() {
        // 15,900원: PG 508.8, 플랫폼 1,590, 부가세 209.9
        var fees = policy.calculate(new BigDecimal("15900"), "CREDIT_CARD");

        assertWon("509", fees.pgFee());
        assertWon("1590", fees.platformFee());
        assertWon("210", fees.feeVat());
        assertWon("13591", fees.netAmount());
    }

    @Test
    void feeWithoutPaymentMethodIsRoundedToWholeWon() {
        var fees = policy.calculate(new BigDecimal("15995"), null);

        assertWon("1600", fees.platformFee());
        assertWon("14395", fees.netAmount());
    }

    @Test
    void flatVirtualAccountFeeNeverDeductsMoreThanTheSalePrice() {
        var fees = policy.calculate(new BigDecimal("450"), "VIRTUAL_ACCOUNT");

        assertWon("400", fees.pgFee());
        assertWon("45", fees.platformFee());
        assertWon("5", fees.feeVat());
        assertWon("0", fees.netAmount());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"CREDIT_CARD", "BANK_TRANSFER", "VIRTUAL_ACCOUNT", "TOSS_PAY", "UNLISTED"})
    void grossAlwaysEqualsFeesPlusNetInWholeWon(String paymentMethod) {
        for (int won = 0; won <= 30_000; won += 7) {
            BigDecimal gross = new BigDecimal(won);
            var fees = policy.calculate(gross, paymentMethod);

            for (BigDecimal part : new BigDecimal[]{fees.pgFee(), fees.platformFee(), fees.feeVat(), fees.netAmount()}) {
                assertTrue(part.signum() >= 0 && part.stripTrailingZeros().scale() <= 0,
                        () -> gross + "원 " + paymentMethod + ": " + part);
            }
            assertEquals(0, gross.compareTo(fees.pgFee().add(fees.platformFee()).add(fees.feeVat()).add(fees.netAmount())),
                    () -> gross + "원 " + paymentMethod + ": " + fees);
        }
    }

    private void assertWon(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }
}
