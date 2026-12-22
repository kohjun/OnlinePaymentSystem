package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VirtualAccountPolicyTest {

    private static final LocalDateTime REQUESTED = LocalDateTime.of(2026, 12, 22, 0, 0);

    // 기본값: 24시간 안에 입금, 유예 10분
    private final VirtualAccountPolicy policy = new VirtualAccountPolicy(new TossPaymentsProperties());

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "VIRTUAL_ACCOUNT, 2026-12-23T00:05:00, none",
            // 결제창에서 카드 대신 가상계좌를 고른 경우
            "CREDIT_CARD,     2026-12-23T00:05:00, METHOD_MISMATCH",
            // 브라우저가 기한을 늘려 재고를 오래 붙잡으려는 경우
            "VIRTUAL_ACCOUNT, 2027-03-20T00:00:00, DUE_DATE_TOO_LONG",
            "VIRTUAL_ACCOUNT, none,                DUE_DATE_UNKNOWN"
    })
    void acceptsOnlyTheRequestedMethodAndDueDate(String requestedMethod, LocalDateTime due, String expected) {
        var issued = PaymentGatewayResult.builder().gatewayStatus("WAITING_FOR_DEPOSIT").virtualAccountDueDate(due).build();

        assertEquals(expected, policy.rejectionOf(requestedMethod, REQUESTED, issued));
    }

    @Test
    void accountIsOverdueOnlyAfterTheGracePeriod() {
        PaymentRecord payment = PaymentRecord.builder().virtualAccountDueDate(REQUESTED).build();

        assertFalse(policy.isOverdue(payment, REQUESTED.plusMinutes(10)));
        assertTrue(policy.isOverdue(payment, REQUESTED.plusMinutes(10).plusSeconds(1)));
    }

    @Test
    void accountWithoutDueDateNeverExpiresByTime() {
        PaymentRecord payment = PaymentRecord.builder().build();

        assertNull(policy.deadline(payment));
        assertFalse(policy.isOverdue(payment, REQUESTED.plusYears(1)));
    }

    @Test
    void depositReversedAfterTheDueDateIsNotClosedImmediately() {
        PaymentRecord payment = PaymentRecord.builder().virtualAccountDueDate(REQUESTED)
                .depositReversedAt(REQUESTED.plusDays(2)).build();

        assertEquals(REQUESTED.plusDays(2).plusMinutes(10), policy.deadline(payment));
    }
}
