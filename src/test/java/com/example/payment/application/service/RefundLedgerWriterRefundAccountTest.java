package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentRefundResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.RefundRecord;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.ProviderCancellationRepository;
import com.example.payment.domain.repository.RefundRecordRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 실패한 환불은 다시 보내지 않는다. 계좌 때문에 거절됐고 구매자가 계좌를 고쳤을 때만 예외다. */
class RefundLedgerWriterRefundAccountTest {

    @ParameterizedTest(name = "{0} account v{1} (refund used v{2}) → retry={3}")
    @CsvSource({
            "FAILED,  REFUND_ACCOUNT_REJECTED: INVALID_BANK, 2, 1, true",
            "FAILED,  REFUND_ACCOUNT_REQUIRED: 계좌 없음,      1, 0, true",
            "FAILED,  REFUND_ACCOUNT_REJECTED: INVALID_BANK, 1, 1, false",
            "FAILED,  Provider cancellation returned HTTP 400, 2, 1, false",
            "UNKNOWN, REFUND_ACCOUNT_REJECTED: INVALID_BANK, 2, 1, false"
    })
    void retriesOnlyARejectedAccountThatWasCorrected(String status, String reason, int accountVersion, int usedVersion, boolean retried) {
        PaymentRecordRepository payments = mock(PaymentRecordRepository.class);
        RefundRecordRepository refunds = mock(RefundRecordRepository.class);
        TossPaymentIntentRepository intents = mock(TossPaymentIntentRepository.class);
        RefundLedgerWriter writer = new RefundLedgerWriter(payments, refunds, mock(OutboxEventService.class),
                mock(ProviderCancellationRepository.class), mock(MarketplaceOrderRepository.class));
        writer.setIntents(intents);
        PaymentRecord payment = PaymentRecord.builder().paymentId("PAY-1").orderId("ORD-1").method("VIRTUAL_ACCOUNT")
                .status("REFUND_FAILED").amount(new BigDecimal("10000")).currency("KRW").build();
        RefundRecord refund = RefundRecord.builder().refundId("RF-1").paymentId("PAY-1").idempotencyKey("order-cancel-1")
                .status(status).failureReason(reason).attemptCount(1).refundAccountVersion(usedVersion).build();
        when(payments.findByIdForUpdate("PAY-1")).thenReturn(Optional.of(payment));
        when(refunds.findByPaymentIdAndIdempotencyKey("PAY-1", "order-cancel-1")).thenReturn(Optional.of(refund));
        when(refunds.findByPaymentIdAndStatusInOrderByCreatedAtAsc(eq("PAY-1"), any()))
                .thenReturn("UNKNOWN".equals(status) ? List.of(refund) : List.of());
        when(refunds.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(intents.findByOrderId("ORD-1")).thenReturn(Optional.of(
                TossPaymentIntent.builder().intentId("I-1").refundAccountVersion(accountVersion).build()));

        var begin = writer.begin("PAY-1", "order-cancel-1", "RF-NEW");

        assertEquals(retried, begin.ready());
        assertEquals("RF-1", begin.refund().getRefundId(), "The same refund ledger row must be reused");
        assertEquals(retried ? 2 : 1, begin.refund().getAttemptCount());
        assertEquals(PaymentRefundResult.isAccountProblem(reason) && retried ? "PROCESSING" : status, begin.refund().getStatus());
    }
}
