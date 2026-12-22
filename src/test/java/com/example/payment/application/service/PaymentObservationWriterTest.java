package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.application.temporal.ReservationWorkflowCommand;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.repository.*;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;

class PaymentObservationWriterTest {
    private final PaymentRecordRepository payments = mock(PaymentRecordRepository.class);
    private final InventoryReservationRecordRepository holds = mock(InventoryReservationRecordRepository.class);
    private final OutboxEventService outbox = mock(OutboxEventService.class);
    private final PaymentObservationWriter writer = new PaymentObservationWriter(payments, holds, outbox,
            new ReservationAuthorizationFence(payments, outbox));

    @Test void existingProcessingPaymentIsNeverAuthorizedAgain() {
        var command = command();
        when(holds.findByIdForUpdate("H-1")).thenReturn(Optional.of(InventoryReservationRecord.builder().status("RESERVED").build()));
        stubPayment("PROCESSING");
        assertFalse(writer.begin(command).authorize());
        verify(payments, never()).saveAndFlush(any());
    }

    @Test void mismatchedProviderResponseIsUncertainNotApproved() {
        stubPayment("PROCESSING");
        var result = approved();
        result.setOrderId("SOMEONE-ELSES-ORDER");
        assertEquals("UNKNOWN", writer.apply(command(), result).getStatus());
    }

    @Test void approvalEventIsWrittenOnlyOnceAndLateErrorsCannotRegressIt() {
        stubPayment("PROCESSING");
        writer.apply(command(), approved());
        writer.apply(command(), approved());
        assertEquals("APPROVED", writer.apply(command(), PaymentGatewayResult.unknown("timeout")).getStatus());
        verify(outbox, times(1)).record(any(), any(), any(), any(), any(), any());
    }

    @Test void refundStateIsNeverReplacedByApproval() {
        stubPayment("REFUND_UNKNOWN");
        assertEquals("REFUND_UNKNOWN", writer.apply(command(), approved()).getStatus());
        verifyNoInteractions(outbox);
    }

    // ---- 가상계좌

    @Test void issuedAccountKeepsStockAndIntentUntilTheDepositDeadline() {
        var payment = virtualAccountPayment("PROCESSING", null);
        LocalDateTime due = LocalDateTime.now().plusHours(24);

        assertEquals("WAITING_FOR_DEPOSIT", virtualAccountWriter().apply(virtualAccountCommand(), waiting(due)).getStatus());

        assertNull(payment.getDepositCloseReason());
        assertEquals(due.plusMinutes(10), hold.getExpiresAt());
        assertEquals("WAITING_FOR_DEPOSIT", intent.getStatus());
        assertEquals("X650", intent.getVirtualAccountNumber());
        assertEquals("WF-1", intent.getWorkflowId());
        verify(notifications).notifyCustomer(any(), eq("VIRTUAL_ACCOUNT_ISSUED"), any(), contains("X650"),
                eq("TOSS_PAYMENT_INTENT"), eq("I-1"), any());
    }

    @Test void overdueAccountFailsOnlyAfterItsCancellationWasAttempted() {
        LocalDateTime due = LocalDateTime.now().minusHours(1);
        var payment = virtualAccountPayment("WAITING_FOR_DEPOSIT", due);
        var writer = virtualAccountWriter();

        // 만료된 계좌도 토스에서는 WAITING_FOR_DEPOSIT다. 닫아야 한다는 표시만 남긴다.
        assertEquals("WAITING_FOR_DEPOSIT", writer.apply(virtualAccountCommand(), waiting(due)).getStatus());
        assertEquals("EXPIRED", payment.getDepositCloseReason());

        assertEquals("FAILED", writer.applyAfterClose(virtualAccountCommand(), waiting(due)).getStatus());
        assertNotNull(payment.getDepositRecheckAt(), "A deposit booked late must still be looked up");
    }

    @Test void depositThatArrivedBeforeTheAccountCouldBeClosedIsApproved() {
        var payment = virtualAccountPayment("WAITING_FOR_DEPOSIT", LocalDateTime.now().minusHours(1));
        payment.setDepositCloseReason("EXPIRED");
        var deposited = approved();
        deposited.setPaymentMethod("VIRTUAL_ACCOUNT");

        assertEquals("APPROVED", virtualAccountWriter().applyAfterClose(virtualAccountCommand(), deposited).getStatus());
        assertNull(payment.getDepositCloseReason());
    }

    @Test void accountCancelledBeforeAnyDepositFailsWithoutARefund() {
        virtualAccountPayment("WAITING_FOR_DEPOSIT", LocalDateTime.now().plusHours(1));
        var cancelled = PaymentGatewayResult.builder().gatewayStatus("REFUNDED").gatewayName("TOSS_PAYMENTS")
                .paymentMethod("VIRTUAL_ACCOUNT").transactionId("KEY-1").orderId("O-1")
                .processedAmount(new BigDecimal("10000")).currency("KRW").build();

        assertEquals("FAILED", virtualAccountWriter().apply(virtualAccountCommand(), cancelled).getStatus());
    }

    @Test void failedLookupKeepsTheIssuedAccountAndClosedAccountStaysClosed() {
        LocalDateTime due = LocalDateTime.now().plusHours(1);
        var payment = virtualAccountPayment("WAITING_FOR_DEPOSIT", due);
        assertEquals("WAITING_FOR_DEPOSIT",
                virtualAccountWriter().apply(virtualAccountCommand(), PaymentGatewayResult.unknown("timeout")).getStatus());

        payment.setStatus("FAILED");
        assertEquals("FAILED", virtualAccountWriter().apply(virtualAccountCommand(), waiting(due)).getStatus());
        assertEquals("FAILED", virtualAccountWriter().apply(virtualAccountCommand(), approved()).getStatus());
    }

    @Test void accountIssuedForACardIntentIsMarkedForClosingAndHiddenFromTheBuyer() {
        var payment = virtualAccountPayment("PROCESSING", null);
        var command = virtualAccountCommand();
        command.setPaymentMethod("CREDIT_CARD");

        virtualAccountWriter().apply(command, waiting(LocalDateTime.now().plusHours(24)));

        assertEquals("METHOD_MISMATCH", payment.getDepositCloseReason());
        assertEquals("CONFIRMING", intent.getStatus());
        assertNull(intent.getVirtualAccountNumber());
        verifyNoInteractions(notifications);
    }

    private final InventoryReservationRecord hold = InventoryReservationRecord.builder().reservationId("H-1")
            .status("RESERVED").expiresAt(LocalDateTime.now().plusMinutes(10)).build();
    private final TossPaymentIntent intent = TossPaymentIntent.builder().intentId("I-1").status("CONFIRMING").build();
    private final MarketplaceNotificationService notifications = mock(MarketplaceNotificationService.class);

    private PaymentObservationWriter virtualAccountWriter() {
        TossPaymentIntentRepository intents = mock(TossPaymentIntentRepository.class);
        when(intents.findByIdForUpdate("I-1")).thenReturn(Optional.of(intent));
        when(holds.findByIdForUpdate("H-1")).thenReturn(Optional.of(hold));
        writer.setVirtualAccountDependencies(intents, new VirtualAccountPolicy(new TossPaymentsProperties()), notifications);
        return writer;
    }

    private PaymentRecord virtualAccountPayment(String status, LocalDateTime due) {
        PaymentRecord payment = PaymentRecord.builder().paymentId("P-1").orderId("O-1").status(status)
                .method("VIRTUAL_ACCOUNT").amount(new BigDecimal("10000")).currency("KRW").createdAt(LocalDateTime.now())
                .virtualAccountNumber(due == null ? null : "X650").virtualAccountDueDate(due).build();
        when(payments.findByIdForUpdate("P-1")).thenReturn(Optional.of(payment));
        return payment;
    }

    private ReservationWorkflowCommand virtualAccountCommand() {
        ReservationWorkflowCommand command = command();
        command.setWorkflowId("WF-1");
        command.setTossIntentId("I-1");
        command.setPaymentMethod("VIRTUAL_ACCOUNT");
        return command;
    }

    private PaymentGatewayResult waiting(LocalDateTime due) {
        return PaymentGatewayResult.builder().gatewayStatus("WAITING_FOR_DEPOSIT").gatewayName("TOSS_PAYMENTS")
                .paymentMethod("VIRTUAL_ACCOUNT").transactionId("KEY-1").orderId("O-1")
                .processedAmount(new BigDecimal("10000")).currency("KRW")
                .virtualAccountBank("신한은행").virtualAccountNumber("X650").virtualAccountDueDate(due).build();
    }

    private void stubPayment(String status) {
        when(payments.findByIdForUpdate("P-1")).thenReturn(Optional.of(PaymentRecord.builder()
                .paymentId("P-1").status(status).build()));
    }

    private ReservationWorkflowCommand command() {
        return ReservationWorkflowCommand.builder().paymentId("P-1").reservationId("H-1")
                .orderId("O-1").tossOrderId("O-1").tossPaymentKey("KEY-1")
                .amount(new BigDecimal("10000")).currency("KRW").build();
    }

    private PaymentGatewayResult approved() {
        return PaymentGatewayResult.builder().success(true).gatewayStatus("APPROVED").gatewayName("TOSS_PAYMENTS")
                .transactionId("KEY-1").orderId("O-1").processedAmount(new BigDecimal("10000")).currency("KRW").build();
    }
}
