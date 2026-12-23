package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.model.marketplace.SellerStatus;
import com.example.payment.domain.model.marketplace.SellerVerificationStatus;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import com.example.payment.infrastructure.security.PayoutAccountNumberCipher;
import com.example.payment.infrastructure.security.PayoutAccountNumberCipherTest;
import com.example.payment.presentation.dto.request.ReviewSellerPayoutAccountRequest;
import com.example.payment.presentation.dto.request.SubmitSellerPayoutAccountRequest;
import com.example.payment.presentation.dto.response.SellerPayoutAccountResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SellerPayoutAccountServiceTest {

    private static final String ACCOUNT_KEY = "ab".repeat(32);
    private static final String TOSS_KEY = "cd".repeat(32);

    private final SellerPayoutAccountRepository payoutAccountRepository = mock(SellerPayoutAccountRepository.class);
    private final SellerProfileRepository sellerProfileRepository = mock(SellerProfileRepository.class);
    private final SellerPayoutAccountService service = new SellerPayoutAccountService(
            payoutAccountRepository,
            sellerProfileRepository,
            new PayoutAccountNumberCipher(ACCOUNT_KEY, tossProperties())
    );

    @Test
    void submitsPayoutAccountForSellerOwnerReview() {
        when(sellerProfileRepository.findSellerIdByOwnerUserId("USER-1")).thenReturn(Optional.of("SELLER-1"));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller()));
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.empty());
        when(payoutAccountRepository.save(any(SellerPayoutAccount.class))).thenAnswer(invocation -> invocation.getArgument(0));

        SubmitSellerPayoutAccountRequest request = new SubmitSellerPayoutAccountRequest();
        request.setAccountRef("vault://accounts/seller-1");
        request.setBankCode("088");
        request.setBankName("Shinhan Bank");
        request.setAccountHolderName("Every Seller");
        request.setAccountLast4("1234");
        request.setNote("Settlement account evidence submitted.");

        SellerPayoutAccountResponse response = service.submitForOwner("USER-1", "CUST-1", request);

        assertEquals("SELLER-1", response.getSellerId());
        assertEquals("vault://accounts/seller-1", response.getAccountRef());
        assertEquals("1234", response.getAccountLast4());
        assertEquals(SellerPayoutAccountStatus.PENDING_REVIEW, response.getStatus());
    }

    @Test
    void approvesPendingPayoutAccount() {
        SellerPayoutAccount account = account(SellerPayoutAccountStatus.PENDING_REVIEW);
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        when(payoutAccountRepository.save(any(SellerPayoutAccount.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ReviewSellerPayoutAccountRequest request = new ReviewSellerPayoutAccountRequest();
        request.setApproved(true);
        request.setNote("Bank account holder matched seller profile.");

        SellerPayoutAccountResponse response = service.review("SELLER-1", "ops-1", request);

        assertEquals(SellerPayoutAccountStatus.VERIFIED, response.getStatus());
        assertEquals("ops-1", response.getReviewedBy());
        assertEquals("Bank account holder matched seller profile.", response.getReviewNote());
    }

    @Test
    void rejectsReviewWhenPayoutAccountIsNotPending() {
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account(SellerPayoutAccountStatus.VERIFIED)));

        ReviewSellerPayoutAccountRequest request = new ReviewSellerPayoutAccountRequest();
        request.setApproved(false);

        assertThrows(IllegalArgumentException.class, () -> service.review("SELLER-1", "ops-1", request));
    }

    @Test
    void submissionWithOnboardingGatewayRequiresTheFullAccountNumber() {
        connectOnboardingGateway();
        when(sellerProfileRepository.findSellerIdByOwnerUserId("USER-1")).thenReturn(Optional.of("SELLER-1"));
        SubmitSellerPayoutAccountRequest request = submission(null);
        request.setAccountRef("vault://accounts/seller-1");
        request.setAccountLast4("1234");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.submitForOwner("USER-1", "CUST-1", request));

        assertTrue(failure.getMessage().contains("계좌번호 전체를 입력해 주세요"), failure.getMessage());
        verify(payoutAccountRepository, never()).save(any());
        verify(sellerProfileRepository, never()).save(any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void approvalIsRefusedInsteadOfRegisteringAnInventedAccountNumber(String ciphertext) {
        SellerOnboardingGateway gateway = connectOnboardingGateway();
        SellerPayoutAccount account = account(SellerPayoutAccountStatus.PENDING_REVIEW);
        account.setAccountNumberCiphertext(ciphertext);
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        ReviewSellerPayoutAccountRequest request = new ReviewSellerPayoutAccountRequest();
        request.setApproved(true);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.review("SELLER-1", "ops-1", request));

        assertTrue(failure.getMessage().contains("계좌번호를 다시 입력해야 합니다"), failure.getMessage());
        assertEquals(SellerPayoutAccountStatus.PENDING_REVIEW, account.getStatus());
        verify(gateway, never()).registerSeller(any());
        verify(payoutAccountRepository, never()).save(any());
    }

    @Test
    void syncRefusesToRegisterAVerifiedAccountWithoutItsNumber() {
        SellerOnboardingGateway gateway = connectOnboardingGateway();
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1"))
                .thenReturn(Optional.of(account(SellerPayoutAccountStatus.VERIFIED)));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller()));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.syncOnboardingStatus("SELLER-1"));

        assertTrue(failure.getMessage().contains("계좌번호를 다시 입력해야 합니다"), failure.getMessage());
        verify(gateway, never()).registerSeller(any());
    }

    @ParameterizedTest
    @EnumSource(value = SellerPayoutAccountStatus.class, names = "VERIFIED", mode = EnumSource.Mode.EXCLUDE)
    void syncDoesNotRegisterAnAccountTheOperatorHasNotVerified(SellerPayoutAccountStatus status) {
        SellerOnboardingGateway gateway = connectOnboardingGateway();
        SellerPayoutAccount account = submitted("110-456-789012");
        account.setStatus(status);
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller()));

        assertThrows(IllegalArgumentException.class, () -> service.syncOnboardingStatus("SELLER-1"));

        verify(gateway, never()).registerSeller(any());
    }

    @Test
    void failedStatusLookupDoesNotReplaceTheSellerStatus() {
        SellerOnboardingGateway gateway = connectOnboardingGateway();
        SellerPayoutAccount account = account(SellerPayoutAccountStatus.VERIFIED);
        account.setProviderSellerId("ts_1");
        account.setProviderSellerStatus(ProviderSellerStatus.APPROVED);
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller()));
        when(gateway.getSellerStatus("ts_1")).thenReturn(new SellerOnboardingGateway.SellerOnboardingResult(
                false, "TOSS_PAYOUTS", "ts_1", null, ProviderSellerStatus.UNREGISTERED, "HTTP_503", "unavailable"));

        assertThrows(ResponseStatusException.class, () -> service.syncOnboardingStatus("SELLER-1"));

        assertEquals(ProviderSellerStatus.APPROVED, account.getProviderSellerStatus());
        verify(payoutAccountRepository, never()).save(any());
    }

    @Test
    void resubmittedAccountDropsTheProviderSellerOfThePreviousBankAccount() {
        connectOnboardingGateway();
        SellerPayoutAccount account = account(SellerPayoutAccountStatus.VERIFIED);
        account.setProviderSellerId("ts_old");
        SellerProfile seller = seller();
        seller.setProviderSellerId("ts_old");
        when(sellerProfileRepository.findSellerIdByOwnerUserId("USER-1")).thenReturn(Optional.of("SELLER-1"));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller));
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        when(payoutAccountRepository.save(any(SellerPayoutAccount.class))).thenAnswer(invocation -> invocation.getArgument(0));

        SellerPayoutAccountResponse response = service.submitForOwner("USER-1", "CUST-1", submission("110-456-789012"));

        assertNull(response.getProviderSellerId());
        assertNull(account.getProviderSellerId());
        assertNull(seller.getProviderSellerId());
        assertEquals(SellerPayoutAccountStatus.PENDING_REVIEW, response.getStatus());
    }

    @Test
    void syncIgnoresTheProviderSellerLeftOnTheProfile() {
        SellerOnboardingGateway gateway = connectOnboardingGateway();
        SellerPayoutAccount account = submitted("110-456-789012");
        account.setStatus(SellerPayoutAccountStatus.VERIFIED);
        SellerProfile seller = seller();
        seller.setProviderSellerId("ts_old");
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller));
        when(gateway.registerSeller(any())).thenReturn(new SellerOnboardingGateway.SellerOnboardingResult(
                true, "TOSS_PAYOUTS", "ts_new", null, ProviderSellerStatus.APPROVAL_REQUIRED, null, null));

        SellerPayoutAccountResponse response = service.syncOnboardingStatus("SELLER-1");

        assertEquals("ts_new", response.getProviderSellerId());
        assertEquals("ts_new", seller.getProviderSellerId());
        verify(gateway, never()).getSellerStatus(any());
    }

    @Test
    void sellerProfileIsReadOnlyAfterTheAccountIsLocked() {
        SellerPayoutAccount account = submitted("110-456-789012");
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        service.syncForOwner("USER-1", "CUST-1");

        InOrder order = inOrder(payoutAccountRepository, sellerProfileRepository);
        order.verify(sellerProfileRepository).findSellerIdByOwnerUserId("USER-1");
        order.verify(payoutAccountRepository).findBySellerIdForUpdate("SELLER-1");
        order.verify(sellerProfileRepository).findById("SELLER-1");
        order.verify(sellerProfileRepository).findSellerIdByOwnerUserId("USER-1");
        order.verify(payoutAccountRepository).findBySellerIdForUpdate("SELLER-1");
        order.verify(sellerProfileRepository).findById("SELLER-1");
        verify(sellerProfileRepository, never()).findByOwnerUserId(any());
    }

    @Test
    void everySubmissionGetsANewProviderReference() {
        SellerPayoutAccount account = submitted("110-456-789012");
        String first = account.getRefSellerId();
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));

        service.submitForOwner("USER-1", "CUST-1", submission("110-999-000000"));

        // 토스는 7~20자만 받고, 삭제한 셀러의 참조값도 다시 받지 않는다.
        assertTrue(first.matches("[A-Z0-9]{7,20}"), first);
        assertTrue(account.getRefSellerId().matches("[A-Z0-9]{7,20}"), account.getRefSellerId());
        assertNotEquals(first, account.getRefSellerId());
    }

    @Test
    void lostRegistrationIsRetriedWithTheSameProviderReference() {
        SellerOnboardingGateway gateway = connectOnboardingGateway();
        SellerPayoutAccount account = submitted("110-456-789012");
        account.setStatus(SellerPayoutAccountStatus.VERIFIED);
        String reference = account.getRefSellerId();
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
        when(gateway.registerSeller(any())).thenReturn(
                new SellerOnboardingGateway.SellerOnboardingResult(false, "TOSS_PAYOUTS", null, reference,
                        ProviderSellerStatus.UNREGISTERED, "HTTP_503", "unavailable"),
                new SellerOnboardingGateway.SellerOnboardingResult(true, "TOSS_PAYOUTS", "ts_1", reference,
                        ProviderSellerStatus.APPROVAL_REQUIRED, null, null));

        service.syncOnboardingStatus("SELLER-1");
        SellerPayoutAccountResponse response = service.syncOnboardingStatus("SELLER-1");

        assertEquals("ts_1", response.getProviderSellerId());
        ArgumentCaptor<SellerOnboardingGateway.SellerOnboardingRequest> sent =
                ArgumentCaptor.forClass(SellerOnboardingGateway.SellerOnboardingRequest.class);
        verify(gateway, org.mockito.Mockito.times(2)).registerSeller(sent.capture());
        assertTrue(sent.getAllValues().stream().allMatch(request -> reference.equals(request.refSellerId())));
    }

    @Test
    void accountNumberOfTheOldFormatMovesToTheDedicatedKey() {
        SellerPayoutAccount account = account(SellerPayoutAccountStatus.VERIFIED);
        account.setAccountNumberCiphertext(PayoutAccountNumberCipherTest.legacyCiphertext("110456789012", TOSS_KEY));
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));

        assertTrue(service.reencryptAccountNumber("SELLER-1"));

        String moved = account.getAccountNumberCiphertext();
        assertTrue(moved.startsWith("v2:"));
        assertEquals("110456789012",
                new PayoutAccountNumberCipher(ACCOUNT_KEY, new TossPayoutsProperties()).decrypt(moved));
        assertTrue(service.reencryptAccountNumber("SELLER-1"));
        verify(payoutAccountRepository).save(account);
    }

    @Test
    void unreadableAccountNumberIsLeftForTheSellerToEnterAgain() {
        SellerPayoutAccount account = account(SellerPayoutAccountStatus.VERIFIED);
        String unreadable = PayoutAccountNumberCipherTest.legacyCiphertext("110456789012", "ef".repeat(32));
        account.setAccountNumberCiphertext(unreadable);
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));

        assertFalse(service.reencryptAccountNumber("SELLER-1"));

        assertEquals(unreadable, account.getAccountNumberCiphertext());
        verify(payoutAccountRepository, never()).save(any());
    }

    private static TossPayoutsProperties tossProperties() {
        TossPayoutsProperties properties = new TossPayoutsProperties();
        properties.setSecurityKey(TOSS_KEY);
        return properties;
    }

    @SuppressWarnings("unchecked")
    private SellerOnboardingGateway connectOnboardingGateway() {
        SellerOnboardingGateway gateway = mock(SellerOnboardingGateway.class);
        ObjectProvider<SellerOnboardingGateway> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gateway);
        service.setOnboardingDependencies(provider);
        return gateway;
    }

    private SellerPayoutAccount submitted(String accountNumber) {
        when(sellerProfileRepository.findSellerIdByOwnerUserId("USER-1")).thenReturn(Optional.of("SELLER-1"));
        when(sellerProfileRepository.findById("SELLER-1")).thenReturn(Optional.of(seller()));
        when(payoutAccountRepository.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.empty());
        when(payoutAccountRepository.save(any(SellerPayoutAccount.class))).thenAnswer(invocation -> invocation.getArgument(0));
        service.submitForOwner("USER-1", "CUST-1", submission(accountNumber));
        ArgumentCaptor<SellerPayoutAccount> saved = ArgumentCaptor.forClass(SellerPayoutAccount.class);
        verify(payoutAccountRepository).save(saved.capture());
        return saved.getValue();
    }

    private SubmitSellerPayoutAccountRequest submission(String accountNumber) {
        SubmitSellerPayoutAccountRequest request = new SubmitSellerPayoutAccountRequest();
        request.setBankCode("088");
        request.setBankName("신한은행");
        request.setAccountHolderName("김판매");
        request.setAccountNumber(accountNumber);
        return request;
    }

    private SellerProfile seller() {
        return SellerProfile.builder()
                .sellerId("SELLER-1")
                .displayName("Every Seller")
                .ownerUserId("USER-1")
                .ownerCustomerId("CUST-1")
                .status(SellerStatus.ACTIVE)
                .verificationStatus(SellerVerificationStatus.VERIFIED)
                .build();
    }

    private SellerPayoutAccount account(SellerPayoutAccountStatus status) {
        return SellerPayoutAccount.builder()
                .payoutAccountId("PACCT-1")
                .sellerId("SELLER-1")
                .accountRef("vault://accounts/seller-1")
                .bankCode("088")
                .bankName("Shinhan Bank")
                .accountHolderName("Every Seller")
                .accountLast4("1234")
                .status(status)
                .submittedAt(LocalDateTime.now())
                .createdAt(LocalDateTime.now())
                .build();
    }
}
