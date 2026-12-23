package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.model.marketplace.MarketplaceOrder;
import com.example.payment.domain.model.marketplace.MarketplaceOrderCancellation;
import com.example.payment.domain.model.marketplace.MarketplaceOrderStatus;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.MarketplaceOrderCancellationRepository;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VirtualAccountDepositWriterTest {

    private final PaymentRecordRepository payments = mock(PaymentRecordRepository.class);
    private final MarketplaceOrderRepository orders = mock(MarketplaceOrderRepository.class);
    private final InventoryReservationRecordRepository reservations = mock(InventoryReservationRecordRepository.class);
    private final MarketplaceOrderCancellationRepository cancellations = mock(MarketplaceOrderCancellationRepository.class);
    private final SellerPayoutService payouts = mock(SellerPayoutService.class);
    private final InventoryRestorationService inventory = mock(InventoryRestorationService.class);
    private final VirtualAccountDepositWriter writer = new VirtualAccountDepositWriter(payments, orders,
            mock(OrderRecordRepository.class), reservations, mock(TossPaymentIntentRepository.class), cancellations,
            payouts, inventory, mock(MarketplaceNotificationService.class), mock(OutboxEventService.class),
            new VirtualAccountPolicy(new TossPaymentsProperties()));

    private final PaymentRecord payment = PaymentRecord.builder().paymentId("PAY-1").orderId("ORD-1").reservationId("RES-1")
            .customerId("C-1").transactionId("KEY-1").status("APPROVED").method("VIRTUAL_ACCOUNT")
            .amount(new BigDecimal("10000")).currency("KRW").virtualAccountNumber("X650")
            .virtualAccountDueDate(LocalDateTime.now().plusHours(1)).build();
    private final MarketplaceOrder order = MarketplaceOrder.builder().marketplaceOrderId("MORD-1").orderId("ORD-1")
            .paymentId("PAY-1").customerId("C-1").sellerId("S-1").status(MarketplaceOrderStatus.PAID).build();

    @BeforeEach
    void setUp() {
        when(payments.findByIdForUpdate("PAY-1")).thenReturn(Optional.of(payment));
        when(orders.findByPaymentId("PAY-1")).thenReturn(Optional.of(order));
        when(orders.findByIdForUpdate("MORD-1")).thenReturn(Optional.of(order));
    }

    @Test
    void reversedDepositLocksTheOrderFirstAndMarksASentPayoutForRecovery() {
        writer.reverse("PAY-1", observed("WAITING_FOR_DEPOSIT"));

        // 정산 가드는 승인된 결제만 통과시키므로 이 상태에서는 발송과 송금이 막힌다.
        assertEquals("WAITING_FOR_DEPOSIT", payment.getStatus());
        assertNotNull(payment.getDepositReversedAt());
        verify(payouts).holdForDepositReversal("MARKETPLACE_ORDER", "MORD-1");
        var locks = inOrder(orders, payments);
        locks.verify(orders).findByIdForUpdate("MORD-1");
        locks.verify(payments).findByIdForUpdate("PAY-1");
    }

    @Test
    void anObservationOfAnotherAmountNeverReversesTheDeposit() {
        PaymentGatewayResult other = observed("WAITING_FOR_DEPOSIT");
        other.setProcessedAmount(new BigDecimal("9000"));

        writer.reverse("PAY-1", other);

        assertEquals("APPROVED", payment.getStatus());
        verifyNoInteractions(payouts);
    }

    /** 분쟁이나 주문 취소로 회수해야 하는 정산금은 다시 입금됐다고 회수 표시를 지우면 안 된다. */
    @ParameterizedTest(name = "disputed={0} cancelled={1} → released={2}")
    @CsvSource({"false,false,true", "true,false,false", "false,true,false"})
    void restoredDepositClearsOnlyItsOwnPayoutRecovery(boolean disputed, boolean cancelled, boolean released) {
        writer.reverse("PAY-1", observed("WAITING_FOR_DEPOSIT"));
        if (disputed) order.setDisputedAt(LocalDateTime.now());
        if (cancelled) when(cancellations.findByMarketplaceOrderId("MORD-1"))
                .thenReturn(Optional.of(MarketplaceOrderCancellation.builder().build()));

        writer.restore("PAY-1", observed("APPROVED"));

        assertEquals("APPROVED", payment.getStatus());
        assertNull(payment.getDepositReversedAt());
        verify(payouts, times(released ? 1 : 0)).releaseDepositHold("MARKETPLACE_ORDER", "MORD-1");
    }

    @Test
    void reversedOrderIsNotCancelledBeforeItsDeadline() {
        writer.reverse("PAY-1", observed("WAITING_FOR_DEPOSIT"));
        assertFalse(writer.expireReversed("PAY-1", observed("WAITING_FOR_DEPOSIT")));
        assertEquals(MarketplaceOrderStatus.PAID, order.getStatus());

        payment.setVirtualAccountDueDate(LocalDateTime.now().minusHours(1));
        payment.setDepositReversedAt(LocalDateTime.now().minusHours(1));
        assertTrue(writer.expireReversed("PAY-1", observed("WAITING_FOR_DEPOSIT")));
        assertEquals(MarketplaceOrderStatus.CANCELLED, order.getStatus());
        verify(inventory).restoreCancelledOrder(any(), anyString());
    }

    @Test
    void shippedOrderWhoseDepositNeverReturnedGoesToDisputeWithoutRestocking() {
        writer.reverse("PAY-1", observed("WAITING_FOR_DEPOSIT"));
        order.setShippedAt(LocalDateTime.now());
        payment.setVirtualAccountDueDate(LocalDateTime.now().minusHours(1));
        payment.setDepositReversedAt(LocalDateTime.now().minusHours(1));

        assertTrue(writer.expireReversed("PAY-1", observed("WAITING_FOR_DEPOSIT")));

        assertEquals(MarketplaceOrderStatus.PAID, order.getStatus());
        assertNotNull(order.getDisputedAt());
        verify(payouts).disputeUnlessSettled("MARKETPLACE_ORDER", "MORD-1");
        verify(inventory, never()).restoreCancelledOrder(any(), any());
    }

    @Test
    void lateDepositIsApprovedForRefundOnlyAfterTheStockWasReturned() {
        when(orders.findByPaymentId("PAY-1")).thenReturn(Optional.empty());
        payment.setStatus("FAILED");
        InventoryReservationRecord hold = InventoryReservationRecord.builder().reservationId("RES-1").status("RESERVED").build();
        when(reservations.findById("RES-1")).thenReturn(Optional.of(hold));

        assertEquals(VirtualAccountDepositWriter.LateDeposit.NOT_READY, writer.recordLateDeposit("PAY-1", observed("APPROVED")));
        assertEquals("FAILED", payment.getStatus());

        hold.setStatus("CANCELLED");
        assertEquals(VirtualAccountDepositWriter.LateDeposit.REFUND_REQUIRED, writer.recordLateDeposit("PAY-1", observed("APPROVED")));
        assertEquals("APPROVED", payment.getStatus());
        assertEquals(VirtualAccountPolicy.LATE_DEPOSIT, payment.getDepositCloseReason());
    }

    private PaymentGatewayResult observed(String status) {
        return PaymentGatewayResult.builder().success("APPROVED".equals(status)).gatewayStatus(status)
                .paymentMethod("VIRTUAL_ACCOUNT").transactionId("KEY-1").orderId("ORD-1")
                .processedAmount(new BigDecimal("10000")).currency("KRW").build();
    }
}
