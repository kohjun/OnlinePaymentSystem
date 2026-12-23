package com.example.payment.application.service;

import com.example.payment.application.dto.*;
import com.example.payment.domain.entity.*;
import com.example.payment.domain.service.PaymentGatewayService;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class RefundCoordinatorTest {
    private final PaymentGatewayFactory factory = mock(PaymentGatewayFactory.class);
    private final PaymentGatewayService gateway = mock(PaymentGatewayService.class);
    private final RefundLedgerWriter writer = mock(RefundLedgerWriter.class);
    private final RefundCoordinator coordinator = new RefundCoordinator(factory, writer);
    private final PaymentRecord payment = PaymentRecord.builder().paymentId("P").transactionId("KEY")
            .method("CARD").amount(new BigDecimal("10000")).currency("KRW").build();
    private final RefundRecord refund = RefundRecord.builder().refundId("R").paymentId("P").idempotencyKey("IDEM")
            .amount(new BigDecimal("7000")).currency("KRW").status("PROCESSING").build();

    @Test void pendingRefundOnlyQueriesAndNeverSubmitsAgain() {
        setup(false);
        assertFalse(coordinator.refund("P", "IDEM", "cancel").success());
        verify(gateway).getPaymentStatus("KEY");
        verify(gateway, never()).refund(any());
    }

    @Test void remainingAmountFromProviderIsUsedInsteadOfOriginalAmount() {
        setup(true);
        when(gateway.refund(any())).thenReturn(PaymentRefundResult.unknown("timeout"));
        when(writer.unknown(any(), any(), any(), any())).thenReturn(new RefundLedgerWriter.ResultRecord(payment, refund));
        coordinator.refund("P", "IDEM", "cancel");
        verify(gateway).refund(argThat(request -> request.getAmount().compareTo(new BigDecimal("7000")) == 0
                && request.getIdempotencyKey().equals("IDEM")));
        verify(writer, never()).failed(any(), any(), any(), any());
    }

    @Test void databaseFailureAfterProviderSuccessIsNotRecordedAsRefundRejection() {
        setup(true);
        var observation = PaymentGatewayResult.builder().gatewayStatus("REFUNDED").build();
        when(gateway.refund(any())).thenReturn(new PaymentRefundResult(PaymentRefundResult.Status.SUCCEEDED, observation, null));
        when(writer.observe(eq("P"), same(observation), same(refund), eq(false)))
                .thenThrow(new IllegalStateException("DB unavailable after provider success"));
        assertThrows(IllegalStateException.class, () -> coordinator.refund("P", "IDEM", "cancel"));
        verify(writer, never()).failed(any(), any(), any(), any());
        verify(writer, never()).unknown(any(), any(), any(), any());
    }

    @Test void depositedAccountIsNotRefundedUntilTheBuyerRegistersARefundAccount() {
        withVirtualAccounts();
        when(refundAccounts.find(payment)).thenReturn(java.util.Optional.empty());
        when(writer.failed(eq("P"), same(refund), any(), any())).thenReturn(new RefundLedgerWriter.ResultRecord(payment, refund));

        assertFalse(coordinator.refund("P", "IDEM", "cancel").success());

        verify(gateway, never()).refund(any());
        verify(writer).failed(eq("P"), same(refund), startsWith(PaymentRefundResult.ACCOUNT_REQUIRED), any());
        verify(notifications).notifyCustomer(any(), eq("REFUND_ACCOUNT_REQUIRED"), any(), any(), eq("REFUND_ACCOUNT"), any(), any());
    }

    @Test void refundAccountIsSentAndACorrectedAccountGetsItsOwnProviderKey() {
        withVirtualAccounts();
        var account = new RefundReceiveAccount("88", "1002003004005", "구매자");
        when(refundAccounts.find(payment)).thenReturn(java.util.Optional.of(account));
        when(gateway.refund(any())).thenReturn(new PaymentRefundResult(PaymentRefundResult.Status.FAILED, null,
                PaymentRefundResult.ACCOUNT_REJECTED + ": INVALID_REFUND_ACCOUNT_NUMBER"));
        when(writer.failed(eq("P"), same(refund), any(), any())).thenReturn(new RefundLedgerWriter.ResultRecord(payment, refund));

        refund.setAttemptCount(1);
        coordinator.refund("P", "IDEM", "cancel");
        refund.setAttemptCount(2);
        coordinator.refund("P", "IDEM", "cancel");

        var requests = org.mockito.ArgumentCaptor.forClass(PaymentRefundRequest.class);
        verify(gateway, times(2)).refund(requests.capture());
        assertSame(account, requests.getAllValues().get(0).getRefundReceiveAccount());
        assertEquals("IDEM", requests.getAllValues().get(0).getIdempotencyKey());
        assertEquals("IDEM-refund-account-2", requests.getAllValues().get(1).getIdempotencyKey());
    }

    @Test void depositReversedWithoutAWebhookIsRecordedInsteadOfRefunded() {
        withVirtualAccounts();
        var waiting = PaymentGatewayResult.builder().gatewayStatus("WAITING_FOR_DEPOSIT").build();
        when(deposits.findDeposited("P")).thenReturn(java.util.Optional.of(payment));
        when(gateway.getPaymentStatus("KEY")).thenReturn(waiting);
        when(writer.begin(eq("P"), eq("IDEM"), any())).thenReturn(new RefundLedgerWriter.BeginResult(false,
                "PAYMENT_NOT_REFUNDABLE", "not refundable", payment, null));

        assertFalse(coordinator.refund("P", "IDEM", "cancel").success());

        org.mockito.InOrder order = inOrder(deposits, writer);
        order.verify(deposits).reverse("P", waiting);
        order.verify(writer).begin(eq("P"), eq("IDEM"), any());
        verify(gateway, never()).refund(any());
    }

    private final RefundAccountService refundAccounts = mock(RefundAccountService.class);
    private final VirtualAccountDepositWriter deposits = mock(VirtualAccountDepositWriter.class);
    private final MarketplaceNotificationService notifications = mock(MarketplaceNotificationService.class);

    private void withVirtualAccounts() {
        payment.setMethod("VIRTUAL_ACCOUNT");
        coordinator.setVirtualAccountDependencies(refundAccounts, deposits, notifications);
        setup(true);
        when(factory.getGateway("VIRTUAL_ACCOUNT")).thenReturn(gateway);
    }

    private void setup(boolean ready) {
        when(factory.getGateway("CARD")).thenReturn(gateway);
        when(writer.begin(eq("P"), eq("IDEM"), any())).thenReturn(new RefundLedgerWriter.BeginResult(ready,
                "REFUND_PROCESSING", "pending", payment, refund));
        when(writer.observe(eq("P"), any(), same(refund), eq(ready)))
                .thenReturn(new RefundLedgerWriter.ResultRecord(payment, refund));
    }
}
