package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.application.dto.PaymentRefundRequest;
import com.example.payment.application.dto.PaymentRefundResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.RefundRecord;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.service.PaymentGatewayService;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VirtualAccountDepositServiceTest {

    private final PaymentRecordRepository payments = mock(PaymentRecordRepository.class);
    private final PaymentGatewayFactory gateways = mock(PaymentGatewayFactory.class);
    private final PaymentGatewayService gateway = mock(PaymentGatewayService.class);
    private final VirtualAccountDepositWriter writer = mock(VirtualAccountDepositWriter.class);
    private final RefundCoordinator refunds = mock(RefundCoordinator.class);
    private final VirtualAccountDepositService service = new VirtualAccountDepositService(
            payments, gateways, writer, refunds, new VirtualAccountPolicy(new TossPaymentsProperties()));
    private final PaymentRecord payment = PaymentRecord.builder().paymentId("PAY-1").transactionId("KEY-1").orderId("ORD-1")
            .method("VIRTUAL_ACCOUNT").amount(new BigDecimal("10000")).currency("KRW").build();

    @BeforeEach
    void setUp() {
        when(gateways.getGateway("VIRTUAL_ACCOUNT")).thenReturn(gateway);
        when(payments.findByTransactionId("KEY-1")).thenReturn(Optional.of(payment));
        when(payments.findById("PAY-1")).thenReturn(Optional.of(payment));
    }

    @Test
    void closingAnAccountTrustsTheLookupAndNeverSendsTheRefundAccount() {
        PaymentGatewayResult deposited = observed("APPROVED");
        when(gateway.refund(any())).thenReturn(PaymentRefundResult.unknown("timeout"));
        when(gateway.getPaymentStatus("KEY-1")).thenReturn(deposited);

        // 취소하는 사이 입금됐다면 돈을 돌려보내지 않고 결제를 이어 가야 한다.
        assertSame(deposited, service.closeAccount(payment));

        ArgumentCaptor<PaymentRefundRequest> request = ArgumentCaptor.forClass(PaymentRefundRequest.class);
        verify(gateway).refund(request.capture());
        assertNull(request.getValue().getRefundReceiveAccount());
        assertNull(request.getValue().getAmount());
    }

    @Test
    void depositForAClosedOrderIsRefunded() {
        payment.setStatus("FAILED");
        when(writer.recordLateDeposit(eq("PAY-1"), any())).thenReturn(VirtualAccountDepositWriter.LateDeposit.REFUND_REQUIRED);
        when(refunds.refund(any(), any(), any())).thenReturn(new RefundCoordinator.RefundOutcome(
                true, "REFUND_SUCCEEDED", "", payment, RefundRecord.builder().status("SUCCEEDED").build()));

        assertTrue(service.apply(observed("APPROVED")));

        verify(refunds).refund(eq("PAY-1"), eq("late-deposit-PAY-1"), any());
        verify(writer).scheduleRecheck("PAY-1", null);
    }

    @Test
    void lateDepositWaitsUntilTheWorkflowReturnedItsStock() {
        payment.setStatus("FAILED");
        when(writer.recordLateDeposit(eq("PAY-1"), any())).thenReturn(VirtualAccountDepositWriter.LateDeposit.NOT_READY);

        assertFalse(service.apply(observed("APPROVED")), "The webhook must be retried");

        verifyNoInteractions(refunds);
        verify(writer).scheduleRecheck(eq("PAY-1"), isNotNull());
    }

    @Test
    void approvedPaymentThatWentBackToWaitingIsReversed() {
        payment.setStatus("APPROVED");
        payment.setVirtualAccountDueDate(LocalDateTime.now().plusHours(1));
        PaymentGatewayResult waiting = observed("WAITING_FOR_DEPOSIT");

        assertTrue(service.apply(waiting));

        verify(writer).reverse("PAY-1", waiting);
        verify(gateway, never()).refund(any());
    }

    @Test
    void reversedDepositIsExpiredOnlyAfterItsDeadlineAndTheAccountIsClosedFirst() {
        payment.setStatus("WAITING_FOR_DEPOSIT");
        payment.setVirtualAccountDueDate(LocalDateTime.now().plusHours(1));
        payment.setDepositReversedAt(LocalDateTime.now().minusHours(3));
        PaymentGatewayResult waiting = observed("WAITING_FOR_DEPOSIT");
        service.apply(waiting);
        verify(writer, never()).expireReversed(any(), any());

        payment.setVirtualAccountDueDate(LocalDateTime.now().minusHours(1));
        when(gateway.getPaymentStatus("KEY-1")).thenReturn(waiting);
        when(writer.expireReversed(any(), any())).thenReturn(true);
        service.apply(waiting);

        verify(gateway).refund(any());
        verify(writer).expireReversed("PAY-1", waiting);
    }

    @Test
    void unavailableLookupChangesNothingAndIsRetried() {
        payment.setStatus("APPROVED");
        when(payments.findByDepositRecheckAtLessThanEqualOrderByDepositRecheckAtAsc(any(), any())).thenReturn(List.of(payment));
        when(gateway.getPaymentStatus("KEY-1")).thenThrow(new IllegalStateException("provider down"));

        service.recheckDue();

        verify(writer).scheduleRecheck(eq("PAY-1"), isNotNull());
        verify(writer, never()).reverse(any(), any());
        verifyNoInteractions(refunds);
    }

    private PaymentGatewayResult observed(String status) {
        return PaymentGatewayResult.builder().success("APPROVED".equals(status)).gatewayStatus(status)
                .paymentMethod("VIRTUAL_ACCOUNT").transactionId("KEY-1").orderId("ORD-1").build();
    }
}
