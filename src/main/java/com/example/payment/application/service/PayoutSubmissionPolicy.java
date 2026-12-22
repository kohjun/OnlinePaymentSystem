package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutScheduleType;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.function.Function;

/** 새 송금을 보내도 되는지와 제공자에게 보낼 값을 정한다. 이미 보낸 송금의 조회에는 관여하지 않는다. */
@Component
@RequiredArgsConstructor
public class PayoutSubmissionPolicy {

    /** 토스가 받는 적요는 최대 7자다. */
    public static final String TRANSACTION_DESCRIPTION = "에브리세일정산";

    /** 부분 승인 셀러는 최근 7일 지급액이 1천만 원에 이르기 전까지만 받을 수 있다. */
    static final BigDecimal PARTIAL_APPROVAL_LIMIT = new BigDecimal("10000000");
    static final int PARTIAL_APPROVAL_WINDOW_DAYS = 7;

    /** 토스가 한 번의 지급 요청으로 받는 최대 금액. */
    static final BigDecimal MAX_REQUEST_AMOUNT = new BigDecimal("1000000000");

    private static final LocalTime EXPRESS_OPENS = LocalTime.of(8, 0);
    private static final LocalTime EXPRESS_CLOSES = LocalTime.of(15, 0);

    private final PayoutBusinessCalendar calendar;
    private final TossPayoutsProperties properties;

    /**
     * @param committedSince 주어진 날짜부터 이 셀러에게 보냈거나 보내는 중인 금액
     */
    public Submission prepare(SellerPayout payout,
                              SellerPayoutAccount account,
                              boolean requiresRegisteredSeller,
                              Function<LocalDate, BigDecimal> committedSince,
                              ZonedDateTime now) {
        if (account == null || account.getStatus() != SellerPayoutAccountStatus.VERIFIED) {
            throw new IllegalArgumentException(
                    "Verified seller payout account is required before payout release: " + payout.getSellerId());
        }
        if (!requiresRegisteredSeller) {
            return new Submission(account.getProviderSellerId(), scheduleTypeOf(payout), payout.getScheduledPayoutDate());
        }

        BigDecimal amount = payout.getNetAmount();
        if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 0
                || amount.compareTo(MAX_REQUEST_AMOUNT) > 0) {
            throw new PayoutTransferBlockedException("PAYOUT_AMOUNT_NOT_PAYABLE",
                    "원 단위로 떨어지는 1원 이상 10억 원 이하의 금액만 송금할 수 있습니다: " + payout.getPayoutId());
        }
        ZonedDateTime seoulNow = now.withZoneSameInstant(PayoutBusinessCalendar.ZONE);
        PayoutScheduleType scheduleType = expressAvailable(payout, seoulNow)
                ? PayoutScheduleType.EXPRESS
                : PayoutScheduleType.SCHEDULED;
        LocalDate payoutDate = scheduleType == PayoutScheduleType.EXPRESS
                ? seoulNow.toLocalDate()
                : nextPayoutDate(payout, seoulNow.toLocalDate());
        requireEligibleSeller(account, amount, committedSince, seoulNow.toLocalDate());
        return new Submission(account.getProviderSellerId(), scheduleType, payoutDate);
    }

    private void requireEligibleSeller(SellerPayoutAccount account,
                                       BigDecimal amount,
                                       Function<LocalDate, BigDecimal> committedSince,
                                       LocalDate today) {
        if (account.getProviderSellerId() == null || account.getProviderSellerId().isBlank()) {
            throw new PayoutTransferBlockedException("PAYOUT_SELLER_NOT_REGISTERED",
                    "지급대행에 등록되지 않은 셀러에게는 송금할 수 없습니다: " + account.getSellerId());
        }
        ProviderSellerStatus status = account.getProviderSellerStatus();
        if (status == ProviderSellerStatus.APPROVED) {
            return;
        }
        if (status != ProviderSellerStatus.PARTIALLY_APPROVED) {
            throw new PayoutTransferBlockedException("PAYOUT_SELLER_NOT_APPROVED",
                    "지급대행 심사가 끝나지 않은 셀러에게는 송금할 수 없습니다: " + status);
        }
        BigDecimal committed = committedSince.apply(today.minusDays(PARTIAL_APPROVAL_WINDOW_DAYS));
        BigDecimal total = (committed != null ? committed : BigDecimal.ZERO).add(amount);
        if (total.compareTo(PARTIAL_APPROVAL_LIMIT) >= 0) {
            throw new PayoutTransferBlockedException("PAYOUT_SELLER_LIMIT_EXCEEDED",
                    "부분 승인 셀러의 7일 지급 한도(1천만 원 미만)를 넘어 송금할 수 없습니다: " + account.getSellerId());
        }
    }

    private LocalDate nextPayoutDate(SellerPayout payout, LocalDate today) {
        // 예약 지급은 다음 날부터 가능하다. 준비 일수를 0으로 두어도 당일로 보내지 않는다.
        LocalDate earliest = today.plusDays(Math.max(1, properties.getPayoutLeadDays()));
        LocalDate scheduled = payout.getScheduledPayoutDate();
        return calendar.firstBusinessDayOnOrAfter(
                scheduled != null && scheduled.isAfter(earliest) ? scheduled : earliest);
    }

    private boolean expressAvailable(SellerPayout payout, ZonedDateTime now) {
        boolean wanted = payout.getScheduleType() == PayoutScheduleType.EXPRESS
                || PayoutScheduleType.EXPRESS.name().equalsIgnoreCase(properties.getDefaultScheduleType());
        LocalDate today = now.toLocalDate();
        return wanted && properties.isExpressEnabled()
                && (payout.getScheduledPayoutDate() == null || !payout.getScheduledPayoutDate().isAfter(today))
                && !now.toLocalTime().isBefore(EXPRESS_OPENS)
                && now.toLocalTime().isBefore(EXPRESS_CLOSES)
                && calendar.isBusinessDay(today);
    }

    private static PayoutScheduleType scheduleTypeOf(SellerPayout payout) {
        return payout.getScheduleType() != null ? payout.getScheduleType() : PayoutScheduleType.SCHEDULED;
    }

    public record Submission(String destinationSellerId, PayoutScheduleType scheduleType, LocalDate payoutDate) {
    }
}
