package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutScheduleType;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PayoutSubmissionPolicyTest {

    // 2026-11-19(목) 10:00 KST
    private static final ZonedDateTime NOW = ZonedDateTime.parse("2026-11-19T01:00:00Z");

    private final TossPayoutsProperties properties = new TossPayoutsProperties();
    private final PayoutSubmissionPolicy policy =
            new PayoutSubmissionPolicy(new PayoutBusinessCalendar(""), properties);
    private final SellerPayout payout = SellerPayout.builder().payoutId("PO-1").sellerId("SELLER-1")
            .netAmount(new BigDecimal("90000.00")).scheduleType(PayoutScheduleType.SCHEDULED).build();
    private final SellerPayoutAccount account = SellerPayoutAccount.builder().sellerId("SELLER-1")
            .status(SellerPayoutAccountStatus.VERIFIED)
            .providerSellerId("ts_1").providerSellerStatus(ProviderSellerStatus.APPROVED).build();

    @Test
    void descriptionFitsTheProviderLimit() {
        assertTrue(PayoutSubmissionPolicy.TRANSACTION_DESCRIPTION.length() <= 7);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-19T01:00:00Z,,2026-11-20",           // 다음 날
            "2026-11-19T01:00:00Z,2026-11-10,2026-11-20", // 이미 지난 지급 예정일
            "2026-11-19T01:00:00Z,2026-11-25,2026-11-25", // 아직 오지 않은 지급 예정일
            "2026-11-20T01:00:00Z,,2026-11-23",           // 금요일이면 월요일
            "2026-12-24T01:00:00Z,,2026-12-28",           // 성탄절과 주말
            "2026-11-19T15:30:00Z,,2026-11-23"            // UTC로는 목요일이지만 한국은 이미 금요일
    })
    void payoutDateIsAFutureBankingDay(ZonedDateTime now, LocalDate scheduled, LocalDate expected) {
        payout.setScheduledPayoutDate(scheduled);

        var submission = prepare(now, BigDecimal.ZERO);

        assertEquals(expected, submission.payoutDate());
        assertEquals(PayoutScheduleType.SCHEDULED, submission.scheduleType());
        assertEquals("ts_1", submission.destinationSellerId());
    }

    @Test
    void zeroLeadDaysStillNeverPaysOnTheSameDay() {
        properties.setPayoutLeadDays(0);
        assertEquals(LocalDate.of(2026, 11, 20), prepare(NOW, BigDecimal.ZERO).payoutDate());
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-19T01:00:00Z,EXPRESS",   // 10:00
            "2026-11-18T23:00:00Z,EXPRESS",   // 08:00
            "2026-11-18T22:59:00Z,SCHEDULED", // 07:59
            "2026-11-19T06:00:00Z,SCHEDULED", // 15:00
            "2026-11-21T01:00:00Z,SCHEDULED"  // 토요일
    })
    void expressIsUsedOnlyWhileTheProviderAcceptsIt(ZonedDateTime now, PayoutScheduleType expected) {
        payout.setScheduleType(PayoutScheduleType.EXPRESS);
        assertEquals(PayoutScheduleType.SCHEDULED, prepare(now, BigDecimal.ZERO).scheduleType());

        properties.setExpressEnabled(true);
        assertEquals(expected, prepare(now, BigDecimal.ZERO).scheduleType());
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(value = ProviderSellerStatus.class, names = {"APPROVED", "PARTIALLY_APPROVED"}, mode = EnumSource.Mode.EXCLUDE)
    void sellerUnderReviewCannotBePaid(ProviderSellerStatus status) {
        account.setProviderSellerStatus(status);
        assertBlocked("PAYOUT_SELLER_NOT_APPROVED", BigDecimal.ZERO);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = " ")
    void sellerWithoutAProviderIdCannotBePaid(String providerSellerId) {
        account.setProviderSellerId(providerSellerId);
        assertBlocked("PAYOUT_SELLER_NOT_REGISTERED", BigDecimal.ZERO);
    }

    @Test
    void partiallyApprovedSellerIsPaidOnlyWithinTheWeeklyLimit() {
        account.setProviderSellerStatus(ProviderSellerStatus.PARTIALLY_APPROVED);
        AtomicReference<LocalDate> since = new AtomicReference<>();

        policy.prepare(payout, account, true, date -> {
            since.set(date);
            return new BigDecimal("9909999");
        }, NOW);

        assertEquals(LocalDate.of(2026, 11, 12), since.get());
        assertBlocked("PAYOUT_SELLER_LIMIT_EXCEEDED", new BigDecimal("9910000"));
        account.setProviderSellerStatus(ProviderSellerStatus.APPROVED);
        prepare(NOW, new BigDecimal("99999999"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0", "-1", "85480.50", "1000000001"})
    void amountTossCannotAcceptIsNotPayable(BigDecimal amount) {
        payout.setNetAmount(amount);
        assertBlocked("PAYOUT_AMOUNT_NOT_PAYABLE", BigDecimal.ZERO);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void accountMustBeVerifiedForEveryProvider(boolean requiresRegisteredSeller) {
        account.setStatus(SellerPayoutAccountStatus.PENDING_REVIEW);
        assertThrows(IllegalArgumentException.class,
                () -> policy.prepare(payout, account, requiresRegisteredSeller, date -> BigDecimal.ZERO, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> policy.prepare(payout, null, requiresRegisteredSeller, date -> BigDecimal.ZERO, NOW));
    }

    @Test
    void ledgerOnlyProviderDoesNotNeedAProviderSeller() {
        account.setProviderSellerId(null);
        account.setProviderSellerStatus(null);
        policy.prepare(payout, account, false, date -> BigDecimal.ZERO, NOW);
    }

    private PayoutSubmissionPolicy.Submission prepare(ZonedDateTime now, BigDecimal committed) {
        return policy.prepare(payout, account, true, since -> committed, now);
    }

    private void assertBlocked(String code, BigDecimal committed) {
        var blocked = assertThrows(PayoutTransferBlockedException.class, () -> prepare(NOW, committed));
        assertEquals(code, blocked.getCode());
    }
}
