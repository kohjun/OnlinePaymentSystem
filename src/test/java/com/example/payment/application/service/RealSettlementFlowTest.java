package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.FulfillmentStatus;
import com.example.payment.domain.model.marketplace.MarketplaceOrder;
import com.example.payment.domain.model.marketplace.MarketplaceOrderStatus;
import com.example.payment.domain.model.marketplace.PayoutScheduleType;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerBusinessType;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.model.marketplace.SettlementStatement;
import com.example.payment.domain.model.marketplace.SettlementStatementStatus;
import com.example.payment.domain.repository.MarketplaceOrderCancellationRepository;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.domain.repository.SettlementStatementRepository;
import com.example.payment.presentation.dto.request.ReviewSellerPayoutAccountRequest;
import com.example.payment.presentation.dto.request.SubmitSellerPayoutAccountRequest;
import com.example.payment.scheduler.AutoConfirmAndSettlementJob;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RealSettlementFlowTest {

    @Test
    void settlementFeePolicyCalculatesMethodSpecificPgPlatformAndVatBreakdown() {
        SettlementFeePolicyService policy = new SettlementFeePolicyService(new BigDecimal("0.100000"), 1);

        var card = policy.calculate(new BigDecimal("100000"), "CREDIT_CARD");
        assertEquals(0, new BigDecimal("3200.00").compareTo(card.pgFee()));
        assertEquals(0, new BigDecimal("10000.00").compareTo(card.platformFee()));
        assertEquals(0, new BigDecimal("1320.00").compareTo(card.feeVat()));
        assertEquals(0, new BigDecimal("85480.00").compareTo(card.netAmount()));

        var transfer = policy.calculate(new BigDecimal("100000"), "BANK_TRANSFER");
        assertEquals(0, new BigDecimal("1800.00").compareTo(transfer.pgFee()));
        assertEquals(0, new BigDecimal("1180.00").compareTo(transfer.feeVat()));
        assertEquals(0, new BigDecimal("87020.00").compareTo(transfer.netAmount()));

        var virtualAccount = policy.calculate(new BigDecimal("100000"), "VIRTUAL_ACCOUNT");
        assertEquals(0, new BigDecimal("400.00").compareTo(virtualAccount.pgFee()));
        assertEquals(0, new BigDecimal("1040.00").compareTo(virtualAccount.feeVat()));
        assertEquals(0, new BigDecimal("88560.00").compareTo(virtualAccount.netAmount()));

        var easyPay = policy.calculate(new BigDecimal("100000"), "TOSS_PAY");
        assertEquals(0, new BigDecimal("3000.00").compareTo(easyPay.pgFee()));
        assertEquals(0, new BigDecimal("85700.00").compareTo(easyPay.netAmount()));
    }

    @Test
    void payoutCoordinatorAcceptsAsyncProcessingTransferWithoutThrowing() {
        SellerPayoutTransferRepository transferRepo = mock(SellerPayoutTransferRepository.class);
        SellerPayoutAccountRepository accountRepo = mock(SellerPayoutAccountRepository.class);
        SellerPayoutRepository payoutRepo = mock(SellerPayoutRepository.class);
        PayoutTransferClaimWriter claimWriter = mock(PayoutTransferClaimWriter.class);
        SellerPayoutTransferGateway gateway = mock(SellerPayoutTransferGateway.class);

        @SuppressWarnings("unchecked")
        ObjectProvider<SellerPayoutTransferGateway> gatewayProvider = mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(gateway.providerName()).thenReturn("TOSS_PAYOUTS");

        SellerPayout payout = SellerPayout.builder()
                .payoutId("PO-ASYNC-1")
                .sellerId("SELLER-1")
                .sourceType("MARKETPLACE_ORDER")
                .sourceId("MORD-1")
                .netAmount(new BigDecimal("85480.00"))
                .status(SellerPayoutStatus.READY_FOR_RELEASE)
                .scheduleType(PayoutScheduleType.SCHEDULED)
                .build();

        SellerPayoutAccount account = SellerPayoutAccount.builder()
                .payoutAccountId("PA-1")
                .sellerId("SELLER-1")
                .accountRef("tok_088_abc")
                .providerSellerId("ts_live_1")
                .status(SellerPayoutAccountStatus.VERIFIED)
                .build();
        when(accountRepo.findBySellerId("SELLER-1")).thenReturn(Optional.of(account));

        SellerPayoutTransfer claimed = SellerPayoutTransfer.builder()
                .transferId("PTR-1")
                .payoutId("PO-ASYNC-1")
                .provider("TOSS_PAYOUTS")
                .idempotencyKey("seller-payout:PO-ASYNC-1")
                .amount(new BigDecimal("85480.00"))
                .currency("KRW")
                .status(PayoutTransferStatus.PROCESSING)
                .build();
        when(claimWriter.claim("PO-ASYNC-1", "TOSS_PAYOUTS")).thenReturn(new PayoutTransferClaimWriter.Claim(claimed, true));
        when(gateway.transfer(any())).thenReturn(new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.PROCESSING, "tp_live_1", null, "seller-payout:PO-ASYNC-1",
                new BigDecimal("85480.00"), "KRW"));
        SellerPayoutTransfer updated = SellerPayoutTransfer.builder()
                .transferId("PTR-1")
                .payoutId("PO-ASYNC-1")
                .providerTransferId("tp_live_1")
                .status(PayoutTransferStatus.PROCESSING)
                .build();
        when(claimWriter.observe(any(), any())).thenReturn(updated);

        SellerPayoutTransferCoordinator coordinator = new SellerPayoutTransferCoordinator(
                transferRepo, accountRepo, payoutRepo, gatewayProvider, claimWriter);
        SellerPayoutTransfer result = coordinator.transfer(payout);

        assertEquals(PayoutTransferStatus.PROCESSING, result.getStatus());
        assertEquals("tp_live_1", result.getProviderTransferId());
    }

    @Test
    void structuredSellerOnboardingEncryptsAccountNumberAndRegistersTossSellerOnApproval() {
        SellerPayoutAccountRepository accountRepo = mock(SellerPayoutAccountRepository.class);
        SellerProfileRepository sellerRepo = mock(SellerProfileRepository.class);
        SellerOnboardingGateway onboardingGateway = mock(SellerOnboardingGateway.class);

        @SuppressWarnings("unchecked")
        ObjectProvider<SellerOnboardingGateway> gatewayProvider = mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(onboardingGateway);

        SellerProfile profile = SellerProfile.builder()
                .sellerId("SELLER-KYC-1")
                .ownerUserId("USR-1")
                .displayName("에브리샵")
                .build();
        when(sellerRepo.findSellerIdByOwnerUserId("USR-1")).thenReturn(Optional.of("SELLER-KYC-1"));
        when(sellerRepo.findById("SELLER-KYC-1")).thenReturn(Optional.of(profile));
        when(sellerRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(accountRepo.findBySellerIdForUpdate("SELLER-KYC-1")).thenReturn(Optional.empty());
        when(accountRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        SellerPayoutAccountService service = new SellerPayoutAccountService(accountRepo, sellerRepo);
        service.setOnboardingDependencies(gatewayProvider, new com.example.payment.infrastructure.gateway.TossPayoutsProperties());

        SubmitSellerPayoutAccountRequest req = new SubmitSellerPayoutAccountRequest();
        req.setBankCode("088");
        req.setBankName("신한은행");
        req.setAccountNumber("110-456-789012");
        req.setAccountHolderName("김판매");
        req.setBusinessType(SellerBusinessType.INDIVIDUAL_BUSINESS);
        req.setBusinessRegistrationNumber("123-45-67890");
        req.setContactEmail("seller@everysale.kr");

        var submitted = service.submitForOwner("USR-1", "CUST-1", req);
        assertEquals("9012", submitted.getAccountLast4());
        assertTrue(submitted.getAccountRef().startsWith("tok_088_"));
        assertNotEquals("110456789012", submitted.getAccountRef());
        assertEquals(SellerBusinessType.INDIVIDUAL_BUSINESS, submitted.getBusinessType());

        ArgumentCaptor<SellerPayoutAccount> savedAccount = ArgumentCaptor.forClass(SellerPayoutAccount.class);
        verify(accountRepo).save(savedAccount.capture());
        SellerPayoutAccount persisted = savedAccount.getValue();
        assertFalse(persisted.getAccountNumberCiphertext().contains("110456789012"));
        when(accountRepo.findBySellerIdForUpdate("SELLER-KYC-1")).thenReturn(Optional.of(persisted));
        when(onboardingGateway.registerSeller(any())).thenReturn(new SellerOnboardingGateway.SellerOnboardingResult(
                true, "TOSS_PAYOUTS", "ts_999", "ESSELLERK1", ProviderSellerStatus.APPROVAL_REQUIRED, null, null));

        ReviewSellerPayoutAccountRequest review = new ReviewSellerPayoutAccountRequest();
        review.setApproved(true);
        review.setNote("검증 완료");

        var reviewed = service.review("SELLER-KYC-1", "ADMIN-1", review);
        assertEquals(SellerPayoutAccountStatus.VERIFIED, reviewed.getStatus());
        assertEquals("ts_999", reviewed.getProviderSellerId());
        assertEquals(ProviderSellerStatus.APPROVAL_REQUIRED, reviewed.getProviderSellerStatus());
        assertEquals("ts_999", profile.getProviderSellerId());
        verify(onboardingGateway).registerSeller(argThat(request ->
                "110456789012".equals(request.accountNumber())));
    }

    @Test
    void autoConfirmAndStatementGenerationExecuteEndToEnd() {
        MarketplaceOrderRepository orderRepo = mock(MarketplaceOrderRepository.class);
        SellerPayoutService payoutService = mock(SellerPayoutService.class);
        MarketplaceOrderService orderService = new MarketplaceOrderService(
                orderRepo,
                payoutService,
                mock(PaymentProcessingService.class),
                mock(MarketplaceNotificationService.class),
                mock(CommerceSettlementGuard.class),
                mock(PlatformTransactionManager.class),
                mock(MarketplaceOrderCancellationRepository.class),
                mock(OrderRecordRepository.class),
                mock(InventoryRestorationService.class)
        );

        MarketplaceOrder dueOrder = MarketplaceOrder.builder()
                .marketplaceOrderId("MORD-DUE-1")
                .sellerId("SELLER-1")
                .status(MarketplaceOrderStatus.PAID)
                .fulfillmentStatus(FulfillmentStatus.SHIPPED)
                .autoConfirmAt(LocalDateTime.now().minusHours(2))
                .build();
        when(orderRepo.findAutoConfirmDueOrderIds(any(), any(), any())).thenReturn(List.of("MORD-DUE-1"));
        when(orderRepo.findByIdForUpdate("MORD-DUE-1")).thenReturn(Optional.of(dueOrder));
        when(orderRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AutoConfirmAndSettlementJob job = new AutoConfirmAndSettlementJob(orderService, payoutService);
        when(payoutService.releaseDueScheduledPayouts(any())).thenReturn(1);
        job.runSettlementCycle();

        assertEquals(FulfillmentStatus.DELIVERED, dueOrder.getFulfillmentStatus());
        assertNotNull(dueOrder.getBuyerConfirmedAt());
        verify(payoutService).markReadyForRelease("MARKETPLACE_ORDER", "MORD-DUE-1");
        verify(payoutService).releaseDueScheduledPayouts(any());

        SellerPayoutRepository payoutRepo = mock(SellerPayoutRepository.class);
        SettlementStatementRepository stmtRepo = mock(SettlementStatementRepository.class);
        SellerPayoutService realPayoutSvc = new SellerPayoutService(
                payoutRepo, mock(SellerPayoutAccountRepository.class), mock(SellerPayoutTransferCoordinator.class));
        realPayoutSvc.setSettlementDependencies(
                new SettlementFeePolicyService(new BigDecimal("0.10"), 0),
                mock(SellerPayoutTransferRepository.class),
                stmtRepo
        );

        SellerPayout released = SellerPayout.builder()
                .payoutId("PO-STMT-1")
                .sellerId("SELLER-1")
                .grossAmount(new BigDecimal("100000.00"))
                .pgFee(new BigDecimal("3200.00"))
                .platformFee(new BigDecimal("10000.00"))
                .feeVat(new BigDecimal("1320.00"))
                .netAmount(new BigDecimal("85480.00"))
                .status(SellerPayoutStatus.RELEASED)
                .releasedAt(LocalDateTime.now())
                .build();
        when(payoutRepo.findBySellerIdAndStatusAndReleasedAtBetweenOrderByReleasedAtAsc(any(), any(), any(), any()))
                .thenReturn(List.of(released));
        when(stmtRepo.findBySellerIdAndPeriodStartAndPeriodEnd(any(), any(), any())).thenReturn(Optional.empty());
        when(stmtRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(payoutRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        SettlementStatement stmt = realPayoutSvc.generateSellerStatement(
                "SELLER-1", LocalDate.now().withDayOfMonth(1), LocalDate.now());
        assertEquals(SettlementStatementStatus.PAID, stmt.getStatus());
        assertEquals(1, stmt.getPayoutCount());
        assertEquals(0, new BigDecimal("85480.00").compareTo(stmt.getNetAmount()));
        assertEquals(stmt.getStatementId(), released.getStatementId());
    }
}
