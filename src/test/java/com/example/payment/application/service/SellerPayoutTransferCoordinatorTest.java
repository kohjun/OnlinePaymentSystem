package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SellerPayoutTransferCoordinatorTest {

    private static final LocalDate PAYOUT_DATE = LocalDate.of(2026, 11, 20);

    private final SellerPayout lockedPayout = payout();
    private final SellerPayoutTransferRepository transferRepository = mock(SellerPayoutTransferRepository.class);
    private final SellerPayoutAccountRepository accountRepository = mock(SellerPayoutAccountRepository.class);
    private final SellerPayoutRepository payoutRepository = mock(SellerPayoutRepository.class);
    private final SellerPayoutTransferGateway gateway = mock(SellerPayoutTransferGateway.class);
    private final ObjectProvider<SellerPayoutTransferGateway> gatewayProvider = mock(ObjectProvider.class);
    private final CommerceSettlementGuard guard = mock(CommerceSettlementGuard.class);
    private final MarketplaceOrderRepository orders = mock(MarketplaceOrderRepository.class);
    private final PayoutTransferClaimWriter writer = new PayoutTransferClaimWriter(
            payoutRepository, transferRepository, orders, guard, accountRepository,
            new PayoutSubmissionPolicy(new PayoutBusinessCalendar(""), new TossPayoutsProperties()));
    private final SellerPayoutTransferCoordinator coordinator = new SellerPayoutTransferCoordinator(
            transferRepository,
            gatewayProvider,
            writer
    );

    @BeforeEach
    void setUp() {
        when(gateway.providerName()).thenReturn("BANK_TEST");
        when(payoutRepository.findSellerId("PAYOUT-1")).thenReturn(Optional.of("SELLER-1"));
        when(payoutRepository.findByPayoutIdForUpdate("PAYOUT-1")).thenReturn(Optional.of(lockedPayout));
        when(transferRepository.findPayoutId(any())).thenReturn(Optional.of("PAYOUT-1"));
        when(transferRepository.saveAndFlush(any())).thenAnswer(call -> {
            SellerPayoutTransfer value = call.getArgument(0);
            when(transferRepository.findById(value.getTransferId())).thenReturn(Optional.of(value));
            return value;
        });
    }

    @Test
    void successfulTransferIsPersistedWithStableIdempotencyKey() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(gateway.providerName()).thenReturn("BANK_TEST");
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.empty());
        when(transferRepository.save(any(SellerPayoutTransfer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(gateway.transfer(any())).thenReturn(receipt("BANK-TX-1"));

        SellerPayoutTransfer result = coordinator.transfer(payout());

        assertEquals(PayoutTransferStatus.SUCCEEDED, result.getStatus());
        assertEquals("BANK-TX-1", result.getProviderTransferId());
        assertEquals(1, result.getAttemptCount());
        verify(gateway).transfer(any(SellerPayoutTransferGateway.TransferRequest.class));
    }

    @Test
    void completedTransferReplayDoesNotCallProviderAgain() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        SellerPayoutTransfer completed = transfer(PayoutTransferStatus.SUCCEEDED);
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.of(completed));

        SellerPayoutTransfer result = coordinator.transfer(payout());

        assertEquals(PayoutTransferStatus.SUCCEEDED, result.getStatus());
        verify(gateway, never()).transfer(any());
        verify(gateway, never()).getStatus(any(), any(), any());
    }

    @Test
    void timeoutMarksTransferUnknownAndDoesNotReleaseSilently() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(gateway.providerName()).thenReturn("BANK_TEST");
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.empty());
        when(transferRepository.save(any(SellerPayoutTransfer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(gateway.transfer(any())).thenThrow(new IllegalStateException("timeout"));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> coordinator.transfer(payout()));

        assertEquals("Payout transfer result is unknown: PAYOUT-1", error.getMessage());
        verify(transferRepository, org.mockito.Mockito.atLeastOnce()).saveAndFlush(any(SellerPayoutTransfer.class));
    }

    @Test
    void unknownTransferUsesProviderStatusLookupInsteadOfSecondTransfer() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        SellerPayoutTransfer unknown = transfer(PayoutTransferStatus.UNKNOWN);
        unknown.setProviderTransferId("BANK-TX-UNKNOWN");
        when(transferRepository.findById("PTR-1")).thenReturn(Optional.of(unknown));
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.of(unknown));
        when(transferRepository.save(any(SellerPayoutTransfer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(gateway.getStatus("BANK-TX-UNKNOWN", "seller-payout:PAYOUT-1", PAYOUT_DATE))
                .thenReturn(receipt("BANK-TX-UNKNOWN"));

        SellerPayoutTransfer result = coordinator.transfer(payout());

        assertEquals(PayoutTransferStatus.SUCCEEDED, result.getStatus());
        verify(gateway, never()).transfer(any());
        verify(gateway).getStatus("BANK-TX-UNKNOWN", "seller-payout:PAYOUT-1", PAYOUT_DATE);
    }

    @Test
    void reconciliationFinalizesUnknownTransferAndReleasesPayoutLedger() {
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        SellerPayoutTransfer unknown = transfer(PayoutTransferStatus.UNKNOWN);
        unknown.setProviderTransferId("BANK-TX-UNKNOWN");
        when(transferRepository.findById("PTR-1")).thenReturn(Optional.of(unknown));
        unknown.setUpdatedAt(LocalDateTime.now().minusMinutes(10));
        when(transferRepository.findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                any(), any(), any(Pageable.class))).thenReturn(List.of(unknown));
        when(transferRepository.save(any(SellerPayoutTransfer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(gateway.getStatus("BANK-TX-UNKNOWN", "seller-payout:PAYOUT-1", PAYOUT_DATE))
                .thenReturn(receipt("BANK-TX-UNKNOWN"));
        SellerPayout payout = payout();
        payout.setStatus(SellerPayoutStatus.READY_FOR_RELEASE);
        when(payoutRepository.findById("PAYOUT-1")).thenReturn(Optional.of(payout));
        when(payoutRepository.findByPayoutIdForUpdate("PAYOUT-1")).thenReturn(Optional.of(payout));
        when(payoutRepository.save(any(SellerPayout.class))).thenAnswer(invocation -> invocation.getArgument(0));

        int reconciled = coordinator.reconcileStaleTransfers(Duration.ofMinutes(5), 50);

        assertEquals(1, reconciled);
        assertEquals(PayoutTransferStatus.SUCCEEDED, unknown.getStatus());
        assertEquals(SellerPayoutStatus.RELEASED, payout.getStatus());
        verify(gateway, never()).transfer(any());
    }

    @Test
    void providerSuccessWithoutTransferIdRemainsUnknown() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.empty());
        when(transferRepository.save(any(SellerPayoutTransfer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(gateway.transfer(any())).thenReturn(new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.SUCCEEDED, null, null));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> coordinator.transfer(payout()));

        assertEquals("Payout transfer did not succeed: UNKNOWN", error.getMessage());
    }

    @Test
    @DisplayName("게이트웨이 빈이 없으면 송금을 시도하지 않는다")
    void missingGatewayIsRejectedBeforeAnyTransfer() {
        when(gatewayProvider.getIfAvailable()).thenReturn(null);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> coordinator.transfer(payout()));

        assertEquals("Seller payout transfer gateway is not configured.", error.getMessage());
        verify(transferRepository, never()).save(any());
    }

    @Test
    @DisplayName("검증되지 않은 정산 계좌로는 송금하지 않는다")
    void unverifiedAccountIsRejected() {
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(accountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(SellerPayoutAccount.builder()
                .payoutAccountId("PACCT-1")
                .sellerId("SELLER-1")
                .accountRef("vault://account/1")
                .status(SellerPayoutAccountStatus.PENDING_REVIEW)
                .build()));

        assertThrows(IllegalArgumentException.class, () -> coordinator.transfer(payout()));

        verify(gateway, never()).transfer(any());
    }

    @Test
    @DisplayName("설정된 제공자와 기존 송금의 제공자가 다르면 진행하지 않는다")
    void providerMismatchIsRejected() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(gateway.providerName()).thenReturn("OTHER_BANK");
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.of(transfer(PayoutTransferStatus.PROCESSING)));

        assertThrows(IllegalStateException.class, () -> coordinator.transfer(payout()));

        verify(gateway, never()).transfer(any());
        verify(gateway, never()).getStatus(any(), any(), any());
    }

    @Test
    @DisplayName("게이트웨이가 null 결과를 주면 UNKNOWN으로 닫는다")
    void nullResultIsTreatedAsUnknown() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1"))
                .thenReturn(Optional.empty());
        when(transferRepository.save(any(SellerPayoutTransfer.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(gateway.transfer(any())).thenReturn(null);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> coordinator.transfer(payout()));

        assertEquals("Payout transfer did not succeed: UNKNOWN", error.getMessage());
    }

    @Test
    @DisplayName("계좌의 셀러 ID가 비워졌으면 프로필에 남은 이전 셀러로 송금하지 않는다")
    void clearedAccountSellerIsNotReplacedByTheProfileSeller() {
        stubVerifiedAccount();
        when(gateway.requiresRegisteredSeller()).thenReturn(true);
        SellerProfileRepository profiles = mock(SellerProfileRepository.class);
        when(profiles.findById("SELLER-1")).thenReturn(Optional.of(
                SellerProfile.builder().sellerId("SELLER-1").providerSellerId("ts_old").build()));

        // 선택 의존성까지 운영과 같게 주입되도록 스프링으로 조립한다.
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SellerPayoutTransferRepository.class, () -> transferRepository);
            context.registerBean(SellerPayoutAccountRepository.class, () -> accountRepository);
            context.registerBean(SellerPayoutRepository.class, () -> payoutRepository);
            context.registerBean(MarketplaceOrderRepository.class, () -> orders);
            context.registerBean(CommerceSettlementGuard.class, () -> guard);
            context.registerBean(SellerPayoutTransferGateway.class, () -> gateway);
            context.registerBean(SellerProfileRepository.class, () -> profiles);
            context.registerBean(TossPayoutsProperties.class, TossPayoutsProperties::new);
            context.register(PayoutBusinessCalendar.class, PayoutSubmissionPolicy.class,
                    PayoutTransferClaimWriter.class, SellerPayoutTransferCoordinator.class);
            context.refresh();
            var blocked = assertThrows(PayoutTransferBlockedException.class,
                    () -> context.getBean(SellerPayoutTransferCoordinator.class).transfer(payout()));
            assertEquals("PAYOUT_SELLER_NOT_REGISTERED", blocked.getCode());
        }

        verify(gateway, never()).transfer(any());
        verify(transferRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("결과를 모르는 송금은 상태 재확인으로 조회만 하고 다시 보내지 않는다")
    void recheckLooksUpAnUnknownTransferWithoutSending() {
        SellerPayoutTransfer unknown = transfer(PayoutTransferStatus.UNKNOWN);
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(transferRepository.findById("PTR-1")).thenReturn(Optional.of(unknown));
        when(gateway.getStatus(null, "seller-payout:PAYOUT-1", PAYOUT_DATE))
                .thenReturn(SellerPayoutTransferGateway.TransferResult.absent("PAYOUT_NOT_FOUND_YET"))
                .thenThrow(new IllegalStateException("timeout"))
                .thenReturn(receipt(PayoutTransferStatus.SUCCEEDED, "BANK-TX-1"));

        assertEquals(PayoutTransferStatus.UNKNOWN, coordinator.recheck("PTR-1").getStatus());
        assertEquals("PAYOUT_NOT_FOUND_YET", unknown.getFailureReason());
        assertEquals(PayoutTransferStatus.UNKNOWN, coordinator.recheck("PTR-1").getStatus());
        assertEquals(PayoutTransferStatus.SUCCEEDED, coordinator.recheck("PTR-1").getStatus());
        assertEquals(SellerPayoutStatus.RELEASED, lockedPayout.getStatus());

        // 결과가 확정된 뒤에는 조회도 하지 않는다.
        coordinator.recheck("PTR-1");
        verify(gateway, org.mockito.Mockito.times(3)).getStatus(any(), any(), any());
        verify(gateway, never()).transfer(any());
    }

    @Test
    @DisplayName("거절된 송금은 자동 정산이 다시 불러도 보내지 않는다")
    void rejectedTransferIsNotSentAgainByAReplay() {
        rejectedTransfer();

        var blocked = assertThrows(PayoutTransferBlockedException.class, () -> coordinator.transfer(payout()));

        assertEquals("PAYOUT_RESEND_REQUIRED", blocked.getCode());
        verify(gateway, never()).transfer(any());
        verify(gateway, never()).getStatus(any(), any(), any());
    }

    @Test
    @DisplayName("보내자마자 거절되면 실패로 끝내고 재송금을 기다린다")
    void explicitRejectionIsRecordedAndReported() {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(gateway.transfer(any())).thenReturn(SellerPayoutTransferGateway.TransferResult.notCreated(
                "seller-payout:PAYOUT-1", "EXCEEDED_PAYOUT_BALANCE_AMOUNT: 잔액 부족"));

        var blocked = assertThrows(PayoutTransferBlockedException.class, () -> coordinator.transfer(payout()));

        assertEquals("PAYOUT_RESEND_REQUIRED", blocked.getCode());
        assertTrue(blocked.getMessage().contains("EXCEEDED_PAYOUT_BALANCE_AMOUNT"));
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, lockedPayout.getStatus());
    }

    @Test
    @DisplayName("거절된 송금은 제공자에 없다는 것을 확인한 뒤 새 참조 키로 다시 보낸다")
    void operatorResendsARejectedTransferWithANewReference() {
        stubVerifiedAccount();
        SellerPayoutTransfer rejected = rejectedTransfer();
        when(gateway.getStatus(null, "seller-payout:PAYOUT-1", PAYOUT_DATE))
                .thenReturn(SellerPayoutTransferGateway.TransferResult.absent("PAYOUT_NOT_FOUND_YET"));
        when(gateway.transfer(any())).thenReturn(new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.PROCESSING, "BANK-TX-2", null,
                "seller-payout:PAYOUT-1:r2", new BigDecimal("90000"), "KRW"));

        SellerPayoutTransfer resent = coordinator.resendRejected(payout(), "OPS-1", "잔액을 채웠습니다.");

        assertEquals("seller-payout:PAYOUT-1:r2", sentRequest().idempotencyKey());
        assertEquals(PayoutTransferStatus.PROCESSING, resent.getStatus());
        assertEquals(2, resent.getAttemptCount());
        assertNull(resent.getSupersededAt());
        assertEquals(PayoutTransferStatus.FAILED, rejected.getStatus());
        assertNotNull(rejected.getSupersededAt());
        assertEquals("OPS-1", rejected.getResentBy());
        assertEquals("잔액을 채웠습니다.", rejected.getResendNote());
    }

    @Test
    @DisplayName("제공자가 만든 뒤 실패로 끝낸 송금도 같은 영수증을 확인하고 다시 보낸다")
    void operatorResendsATransferThatFailedAtTheProvider() {
        stubVerifiedAccount();
        SellerPayoutTransfer rejected = rejectedTransfer();
        rejected.setProviderTransferId("BANK-TX-1");
        when(gateway.getStatus("BANK-TX-1", "seller-payout:PAYOUT-1", PAYOUT_DATE)).thenReturn(
                receipt(PayoutTransferStatus.FAILED, "BANK-TX-1"));
        when(gateway.transfer(any())).thenReturn(new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.PROCESSING, "BANK-TX-2", null,
                "seller-payout:PAYOUT-1:r2", new BigDecimal("90000"), "KRW"));

        coordinator.resendRejected(payout(), "OPS-1", "계좌를 고쳤습니다.");

        assertEquals("seller-payout:PAYOUT-1:r2", sentRequest().idempotencyKey());
        assertNotNull(rejected.getSupersededAt());
    }

    @Test
    @DisplayName("이전 송금의 결과를 확인하지 못하면 다시 보내지 않는다")
    void resendStopsWhenTheLookupIsInconclusive() {
        stubVerifiedAccount();
        SellerPayoutTransfer rejected = rejectedTransfer();
        when(gateway.getStatus(any(), any(), any()))
                .thenReturn(SellerPayoutTransferGateway.TransferResult.unknown("PAYOUT_LOOKUP_HTTP_503"))
                .thenThrow(new IllegalStateException("timeout"))
                .thenReturn(null);

        for (int attempt = 0; attempt < 3; attempt++) {
            var blocked = assertThrows(PayoutTransferBlockedException.class,
                    () -> coordinator.resendRejected(payout(), "OPS-1", "확인"));
            assertEquals("PAYOUT_RESEND_NOT_CONFIRMED", blocked.getCode());
        }

        verify(gateway, never()).transfer(any());
        assertEquals(PayoutTransferStatus.FAILED, rejected.getStatus());
        assertNull(rejected.getSupersededAt());
    }

    @Test
    @DisplayName("제공자가 번호를 준 송금은 기간 조회에 없다는 답만으로 다시 보내지 않는다")
    void absenceCannotContradictAKnownProviderTransfer() {
        stubVerifiedAccount();
        rejectedTransfer().setProviderTransferId("BANK-TX-1");
        when(gateway.getStatus(any(), any(), any()))
                .thenReturn(SellerPayoutTransferGateway.TransferResult.absent("PAYOUT_NOT_FOUND_YET"));

        assertThrows(PayoutTransferBlockedException.class,
                () -> coordinator.resendRejected(payout(), "OPS-1", "확인"));

        verify(gateway, never()).transfer(any());
    }

    @Test
    @DisplayName("거절로 알던 송금이 실제로는 입금됐으면 장부를 바로잡고 다시 보내지 않는다")
    void resendRepairsTheLedgerWhenTheTransferActuallySucceeded() {
        stubVerifiedAccount();
        SellerPayoutTransfer rejected = rejectedTransfer();
        when(gateway.getStatus(null, "seller-payout:PAYOUT-1", PAYOUT_DATE)).thenReturn(receipt("BANK-TX-1"));

        var blocked = assertThrows(PayoutTransferBlockedException.class,
                () -> coordinator.resendRejected(payout(), "OPS-1", "확인"));

        assertEquals("PAYOUT_RESEND_NOT_CONFIRMED", blocked.getCode());
        assertEquals(PayoutTransferStatus.SUCCEEDED, rejected.getStatus());
        assertEquals(SellerPayoutStatus.RELEASED, lockedPayout.getStatus());
        verify(gateway, never()).transfer(any());
    }

    @ParameterizedTest
    @EnumSource(value = PayoutTransferStatus.class, names = "FAILED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("거절이 확인되지 않은 송금은 운영자도 다시 보낼 수 없다")
    void onlyARejectedTransferCanBeResent(PayoutTransferStatus status) {
        stubVerifiedAccount();
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1")).thenReturn(Optional.of(transfer(status)));

        var blocked = assertThrows(PayoutTransferBlockedException.class,
                () -> coordinator.resendRejected(payout(), "OPS-1", "확인"));

        assertEquals("PAYOUT_RESEND_NOT_ALLOWED", blocked.getCode());
        verify(gateway, never()).transfer(any());
        verify(gateway, never()).getStatus(any(), any(), any());
    }

    @Test
    @DisplayName("재조정 파라미터가 유효하지 않으면 배치를 돌리지 않는다")
    void reconciliationRejectsInvalidArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> coordinator.reconcileStaleTransfers(Duration.ZERO, 50));
        assertThrows(IllegalArgumentException.class,
                () -> coordinator.reconcileStaleTransfers(Duration.ofMinutes(5), 0));
    }

    private SellerPayoutTransferGateway.TransferResult receipt(String providerId) {
        return new SellerPayoutTransferGateway.TransferResult(PayoutTransferStatus.SUCCEEDED, providerId, null,
                "seller-payout:PAYOUT-1", new BigDecimal("90000"), "KRW");
    }

    private SellerPayoutTransferGateway.TransferResult receipt(PayoutTransferStatus status, String providerId) {
        return new SellerPayoutTransferGateway.TransferResult(status, providerId, null,
                "seller-payout:PAYOUT-1", new BigDecimal("90000"), "KRW");
    }

    private SellerPayoutTransfer rejectedTransfer() {
        SellerPayoutTransfer rejected = transfer(PayoutTransferStatus.FAILED);
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        when(transferRepository.findCurrentByPayoutId("PAYOUT-1")).thenReturn(Optional.of(rejected));
        when(transferRepository.findById("PTR-1")).thenReturn(Optional.of(rejected));
        return rejected;
    }

    private SellerPayoutTransferGateway.TransferRequest sentRequest() {
        ArgumentCaptor<SellerPayoutTransferGateway.TransferRequest> sent =
                ArgumentCaptor.forClass(SellerPayoutTransferGateway.TransferRequest.class);
        verify(gateway).transfer(sent.capture());
        return sent.getValue();
    }

    private void stubVerifiedAccount() {
        when(accountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(SellerPayoutAccount.builder()
                .payoutAccountId("PACCT-1")
                .sellerId("SELLER-1")
                .accountRef("vault://account/1")
                .status(SellerPayoutAccountStatus.VERIFIED)
                .build()));
    }

    private SellerPayout payout() {
        return SellerPayout.builder()
                .status(SellerPayoutStatus.READY_FOR_RELEASE)
                .payoutId("PAYOUT-1")
                .sellerId("SELLER-1")
                .netAmount(new BigDecimal("90000.00"))
                .build();
    }

    private SellerPayoutTransfer transfer(PayoutTransferStatus status) {
        return SellerPayoutTransfer.builder()
                .transferId("PTR-1")
                .payoutId("PAYOUT-1")
                .idempotencyKey("seller-payout:PAYOUT-1")
                .amount(new BigDecimal("90000.00"))
                .currency("KRW")
                .provider("BANK_TEST")
                .status(status)
                .payoutDate(PAYOUT_DATE)
                .attemptCount(1)
                .build();
    }
}
