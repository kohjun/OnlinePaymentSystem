package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.MarketplaceOrder;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Optional;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PayoutTransferClaimWriterTest {
    private final SellerPayoutRepository payouts = mock(SellerPayoutRepository.class);
    private final SellerPayoutTransferRepository transfers = mock(SellerPayoutTransferRepository.class);
    private final MarketplaceOrderRepository orders = mock(MarketplaceOrderRepository.class);
    private final CommerceSettlementGuard guard = mock(CommerceSettlementGuard.class);
    private final SellerPayoutAccountRepository accounts = mock(SellerPayoutAccountRepository.class);
    private final PayoutTransferClaimWriter writer = new PayoutTransferClaimWriter(payouts, transfers, orders, guard,
            accounts, new PayoutSubmissionPolicy(new PayoutBusinessCalendar(""), new TossPayoutsProperties()));
    private final MarketplaceOrder order = MarketplaceOrder.builder().marketplaceOrderId("ORDER-1").build();
    private final SellerPayout payout = SellerPayout.builder().payoutId("PAYOUT-1")
            .status(SellerPayoutStatus.READY_FOR_RELEASE).build();
    private final SellerPayoutTransfer transfer = SellerPayoutTransfer.builder().transferId("TRANSFER-1")
            .payoutId("PAYOUT-1").idempotencyKey("seller-payout:PAYOUT-1")
            .amount(new BigDecimal("90000.00")).currency("KRW")
            .status(PayoutTransferStatus.PROCESSING).build();

    @org.junit.jupiter.api.BeforeEach
    void stubLockedRecords() {
        when(payouts.findMarketplaceOrderId("PAYOUT-1")).thenReturn(Optional.of("ORDER-1"));
        when(orders.findByIdForUpdate("ORDER-1")).thenReturn(Optional.of(order));
        when(payouts.findByPayoutIdForUpdate("PAYOUT-1")).thenReturn(Optional.of(payout));
        when(transfers.findPayoutId("TRANSFER-1")).thenReturn(Optional.of("PAYOUT-1"));
        when(transfers.findById("TRANSFER-1")).thenReturn(Optional.of(transfer));
        when(transfers.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
    }

    @ParameterizedTest
    @EnumSource(value = SellerPayoutStatus.class, names = {"CANCELLED", "DISPUTED"})
    void lateProviderSuccessRequiresRecoveryAfterRefundOrDispute(SellerPayoutStatus status) {
        payout.setStatus(status);
        var result = writer.observe("TRANSFER-1", verifiedReceipt());
        assertEquals(PayoutTransferStatus.SUCCEEDED, result.getStatus());
        assertEquals("PROVIDER-1", result.getProviderTransferId());
        assertEquals(SellerPayoutStatus.RECOVERY_REQUIRED, payout.getStatus());
        assertNotNull(payout.getReleasedAt());
        var locks = inOrder(orders, payouts);
        locks.verify(orders).findByIdForUpdate("ORDER-1");
        locks.verify(payouts).findByPayoutIdForUpdate("PAYOUT-1");
    }

    @Test
    void unresolvedRefundBlocksReleaseEvenBeforePayoutStatusIsUpdated() {
        doThrow(new IllegalStateException("Refund pending")).when(guard).requireClear(order);
        writer.observe("TRANSFER-1", verifiedReceipt());
        assertEquals(SellerPayoutStatus.RECOVERY_REQUIRED, payout.getStatus());
        assertEquals(PayoutTransferStatus.SUCCEEDED, transfer.getStatus());
    }

    @Test
    void lateUnknownObservationCannotUndoCompletedRecovery() {
        transfer.setStatus(PayoutTransferStatus.SUCCEEDED);
        transfer.setProviderTransferId("PROVIDER-1");
        payout.setStatus(SellerPayoutStatus.RECOVERED);
        writer.observe("TRANSFER-1", SellerPayoutTransferGateway.TransferResult.unknown("Lookup timeout"));
        assertEquals(SellerPayoutStatus.RECOVERED, payout.getStatus());
        assertEquals(PayoutTransferStatus.SUCCEEDED, transfer.getStatus());
        assertEquals("PROVIDER-1", transfer.getProviderTransferId());
        verify(payouts, never()).save(any());
        verify(transfers, never()).saveAndFlush(any());
    }

    @Test
    void repeatedClaimCannotAuthorizeAnotherOutgoingTransfer() {
        when(transfers.findCurrentByPayoutId("PAYOUT-1")).thenReturn(Optional.of(transfer));
        var result = writer.claim("PAYOUT-1", "TOSS_PAYOUTS", true);
        assertFalse(result.submit());
        assertSame(transfer, result.transfer());
        verify(transfers, never()).saveAndFlush(any());
    }

    private SellerPayoutTransferGateway.TransferResult verifiedReceipt() {
        return new SellerPayoutTransferGateway.TransferResult(PayoutTransferStatus.SUCCEEDED, "PROVIDER-1", null,
                "seller-payout:PAYOUT-1", new BigDecimal("90000"), "KRW");
    }

    @ParameterizedTest
    @EnumSource(value = PayoutTransferStatus.class, names = {"SUCCEEDED", "FAILED", "PROCESSING"})
    void unverifiedReceiptCannotFinalizeOrChangeProviderIdentity(PayoutTransferStatus status) {
        transfer.setProviderTransferId("PROVIDER-1");
        writer.observe("TRANSFER-1", new SellerPayoutTransferGateway.TransferResult(status, "OTHER", null,
                "seller-payout:PAYOUT-1", new BigDecimal("90000"), "KRW"));
        assertEquals(PayoutTransferStatus.UNKNOWN, transfer.getStatus());
        assertEquals("PROVIDER-1", transfer.getProviderTransferId());
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, payout.getStatus());
        verify(payouts, never()).save(any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "wrong,90000,KRW", "seller-payout:PAYOUT-1,89999,KRW", "seller-payout:PAYOUT-1,90000,USD"
    })
    void receiptMismatchRetainsLedgerAndLaterCorrectReceiptRecovers(String reference, BigDecimal amount, String currency) {
        writer.observe("TRANSFER-1", new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.SUCCEEDED, "WRONG-RECEIPT", null, reference, amount, currency));
        assertEquals(PayoutTransferStatus.UNKNOWN, transfer.getStatus());
        assertNull(transfer.getProviderTransferId());
        assertEquals("PAYOUT_RESPONSE_MISMATCH", transfer.getFailureReason());
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, payout.getStatus());
        assertNull(transfer.getCompletedAt());
        writer.observe("TRANSFER-1", verifiedReceipt());
        assertEquals(PayoutTransferStatus.SUCCEEDED, transfer.getStatus());
        assertEquals("PROVIDER-1", transfer.getProviderTransferId());
        assertEquals(SellerPayoutStatus.RELEASED, payout.getStatus());
    }

    @Test
    void successWithoutReceiptEvidenceRemainsUnknown() {
        writer.observe("TRANSFER-1", SellerPayoutTransferGateway.TransferResult.succeeded("PROVIDER-1"));
        assertEquals(PayoutTransferStatus.UNKNOWN, transfer.getStatus());
        assertNull(transfer.getProviderTransferId());
        verify(payouts, never()).save(any());
    }

    @Test
    void verifiedProviderRejectionDoesNotReleasePayout() {
        writer.observe("TRANSFER-1", new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.FAILED, "PROVIDER-1", "REJECTED",
                "seller-payout:PAYOUT-1", new BigDecimal("90000"), "KRW"));
        assertEquals(PayoutTransferStatus.FAILED, transfer.getStatus());
        assertEquals("PROVIDER-1", transfer.getProviderTransferId());
        assertEquals("REJECTED", transfer.getFailureReason());
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, payout.getStatus());
        verify(payouts, never()).save(any());
    }

    @Test
    void claimLocksTheAccountFirstAndStoresWhatWillBeSent() {
        stubSubmittableAccount();

        var claim = writer.claim("PAYOUT-1", "TOSS_PAYOUTS", true);

        assertTrue(claim.submit());
        assertEquals("tok_1", claim.accountRef());
        SellerPayoutTransfer created = claim.transfer();
        assertEquals("seller-payout:PAYOUT-1", created.getIdempotencyKey());
        assertEquals("ts_1", created.getDestinationSellerId());
        assertTrue(created.getTransactionDescription().length() <= 7);
        assertTrue(created.getPayoutDate().isAfter(LocalDate.now(PayoutBusinessCalendar.ZONE)));
        assertEquals(1, created.getAttemptCount());
        var locks = inOrder(accounts, orders, payouts);
        locks.verify(accounts).findBySellerIdForUpdate("SELLER-1");
        locks.verify(orders).findByIdForUpdate("ORDER-1");
        locks.verify(payouts).findByPayoutIdForUpdate("PAYOUT-1");
    }

    @Test
    void sellerThatIsNotApprovedNeverGetsATransferRecord() {
        stubSubmittableAccount().setProviderSellerStatus(ProviderSellerStatus.KYC_REQUIRED);

        var blocked = assertThrows(PayoutTransferBlockedException.class,
                () -> writer.claim("PAYOUT-1", "TOSS_PAYOUTS", true));

        assertEquals("PAYOUT_SELLER_NOT_APPROVED", blocked.getCode());
        verify(transfers, never()).saveAndFlush(any());
    }

    @Test
    void rejectionBeforeCreationIsTerminalWithoutAProviderReceipt() {
        writer.observe("TRANSFER-1", SellerPayoutTransferGateway.TransferResult.notCreated(
                "seller-payout:PAYOUT-1", "INVALID_PAYOUT_DATE: 휴일"));

        assertEquals(PayoutTransferStatus.FAILED, transfer.getStatus());
        assertEquals("NOT_CREATED", transfer.getProviderStatus());
        assertEquals("INVALID_PAYOUT_DATE: 휴일", transfer.getFailureReason());
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, payout.getStatus());
    }

    @Test
    void rejectionBeforeCreationIsIgnoredWhenItDoesNotBelongToThisTransfer() {
        writer.observe("TRANSFER-1", SellerPayoutTransferGateway.TransferResult.notCreated("other", "INVALID_PAYOUT_DATE"));
        assertEquals(PayoutTransferStatus.UNKNOWN, transfer.getStatus());

        transfer.setProviderTransferId("PROVIDER-1");
        writer.observe("TRANSFER-1", SellerPayoutTransferGateway.TransferResult.notCreated(
                "seller-payout:PAYOUT-1", "INVALID_PAYOUT_DATE"));
        assertEquals(PayoutTransferStatus.UNKNOWN, transfer.getStatus());
    }

    @Test
    void failedLookupDoesNotReopenAConfirmedRejection() {
        transfer.setStatus(PayoutTransferStatus.FAILED);
        transfer.setFailureReason("INVALID_PAYOUT_DATE");

        writer.observe("TRANSFER-1", SellerPayoutTransferGateway.TransferResult.unknown("timeout"));

        assertEquals(PayoutTransferStatus.FAILED, transfer.getStatus());
        assertEquals("INVALID_PAYOUT_DATE", transfer.getFailureReason());
        verify(transfers, never()).saveAndFlush(any());
    }

    @Test
    void lateSuccessOfASupersededTransferRequiresRecovery() {
        transfer.setStatus(PayoutTransferStatus.FAILED);
        transfer.setSupersededAt(LocalDateTime.now());

        writer.observe("TRANSFER-1", verifiedReceipt());

        assertEquals(PayoutTransferStatus.SUCCEEDED, transfer.getStatus());
        assertEquals(SellerPayoutStatus.RECOVERY_REQUIRED, payout.getStatus());
    }

    @Test
    void resendIsRefusedWhenAnyTransferOfThePayoutMayHaveBeenSent() {
        stubSubmittableAccount();
        transfer.setStatus(PayoutTransferStatus.FAILED);
        transfer.setAttemptCount(1);
        when(transfers.existsByPayoutIdAndStatusNot("PAYOUT-1", PayoutTransferStatus.FAILED)).thenReturn(true);
        assertResendRefused();

        when(transfers.existsByPayoutIdAndStatusNot("PAYOUT-1", PayoutTransferStatus.FAILED)).thenReturn(false);
        transfer.setSupersededAt(LocalDateTime.now());
        assertResendRefused();
    }

    @Test
    void resendIsBlockedByAnOpenDisputeOrRefund() {
        stubSubmittableAccount();
        transfer.setStatus(PayoutTransferStatus.FAILED);
        transfer.setAttemptCount(1);
        doThrow(new IllegalStateException("Refund pending")).when(guard).requireClear(order);

        assertThrows(IllegalStateException.class,
                () -> writer.claimResend("TRANSFER-1", "TOSS_PAYOUTS", true, "OPS-1", "확인"));

        verify(transfers, times(1)).saveAndFlush(any());
    }

    private void assertResendRefused() {
        var blocked = assertThrows(PayoutTransferBlockedException.class,
                () -> writer.claimResend("TRANSFER-1", "TOSS_PAYOUTS", true, "OPS-1", "확인"));
        assertEquals("PAYOUT_RESEND_NOT_ALLOWED", blocked.getCode());
        verify(transfers, never()).saveAndFlush(any());
    }

    private SellerPayoutAccount stubSubmittableAccount() {
        payout.setSellerId("SELLER-1");
        payout.setNetAmount(new BigDecimal("90000.00"));
        SellerPayoutAccount account = SellerPayoutAccount.builder().payoutAccountId("PACCT-1").sellerId("SELLER-1")
                .accountRef("tok_1").providerSellerId("ts_1").providerSellerStatus(ProviderSellerStatus.APPROVED)
                .status(SellerPayoutAccountStatus.VERIFIED).build();
        when(payouts.findSellerId("PAYOUT-1")).thenReturn(Optional.of("SELLER-1"));
        when(accounts.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        return account;
    }
}
