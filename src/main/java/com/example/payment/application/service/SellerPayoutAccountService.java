package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerBusinessType;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.infrastructure.security.PayoutAccountNumberCipher;
import com.example.payment.presentation.dto.request.ReviewSellerPayoutAccountRequest;
import com.example.payment.presentation.dto.request.SubmitSellerPayoutAccountRequest;
import com.example.payment.presentation.dto.response.SellerPayoutAccountResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class SellerPayoutAccountService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String REF_SELLER_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final SellerPayoutAccountRepository payoutAccountRepository;
    private final SellerProfileRepository sellerProfileRepository;
    private final PayoutAccountNumberCipher accountNumberCipher;
    private ObjectProvider<SellerOnboardingGateway> onboardingGatewayProvider;

    @Autowired(required = false)
    public void setOnboardingDependencies(ObjectProvider<SellerOnboardingGateway> onboardingGatewayProvider) {
        this.onboardingGatewayProvider = onboardingGatewayProvider;
    }

    @Transactional(readOnly = true)
    public Optional<SellerPayoutAccountResponse> getForOwner(String ownerUserId, String ownerCustomerId) {
        String sellerId = requireSellerIdForOwner(ownerUserId, ownerCustomerId);
        return payoutAccountRepository.findBySellerId(sellerId).map(this::toResponse);
    }

    @Transactional
    public SellerPayoutAccountResponse submitForOwner(String ownerUserId,
                                                      String ownerCustomerId,
                                                      SubmitSellerPayoutAccountRequest request) {
        String sellerId = requireSellerIdForOwner(ownerUserId, ownerCustomerId);
        // 승인·동기화가 지급대행 응답을 기다리는 동안 제출이 끼어들면 이전 셀러 ID가 되살아난다. 셋 다 계좌를 먼저 잠근다.
        SellerPayoutAccount account = payoutAccountRepository.findBySellerIdForUpdate(sellerId)
                .orElseGet(() -> SellerPayoutAccount.builder()
                        .payoutAccountId("PACCT-" + shortId())
                        .sellerId(sellerId)
                        .createdAt(LocalDateTime.now())
                        .build());

        ResolvedAccountMaterial material = resolveAccountMaterial(request);
        account.setAccountRef(material.accountRef());
        account.setBankCode(request.getBankCode().trim());
        account.setBankName(request.getBankName().trim());
        account.setAccountHolderName(request.getAccountHolderName().trim());
        account.setAccountLast4(material.accountLast4());
        account.setAccountNumberCiphertext(material.ciphertext());

        SellerBusinessType businessType = request.getBusinessType() != null
                ? request.getBusinessType()
                : SellerBusinessType.INDIVIDUAL;
        String legalName = defaultText(trimToNull(request.getLegalName()), request.getAccountHolderName().trim());
        String businessRegNo = normalizeDigits(request.getBusinessRegistrationNumber());
        if (businessType != SellerBusinessType.INDIVIDUAL
                && (businessRegNo == null || businessRegNo.length() < 10)) {
            throw new IllegalArgumentException("사업자등록번호 10자리를 정확히 입력해 주세요.");
        }

        account.setBusinessType(businessType);
        account.setLegalName(legalName);
        account.setBusinessRegistrationNumber(businessRegNo);
        account.setContactEmail(trimToNull(request.getContactEmail()));
        account.setContactPhone(trimToNull(request.getContactPhone()));
        // 이전 계좌로 등록한 셀러 ID가 남으면 새 계좌를 승인해도 정산금이 이전 계좌로 나간다.
        account.setProviderSellerId(null);
        account.setProviderSellerStatus(ProviderSellerStatus.UNREGISTERED);
        // 토스는 한 번 쓴 refSellerId를 다시 받지 않는다. 등록 응답을 잃어도 같은 값으로 재시도하도록 미리 저장한다.
        account.setRefSellerId(newRefSellerId());
        account.setStatus(SellerPayoutAccountStatus.PENDING_REVIEW);
        account.setReviewNote(trimToNull(request.getNote()));
        account.setSubmittedAt(LocalDateTime.now());
        account.setReviewedBy(null);
        account.setReviewedAt(null);

        SellerProfile profile = sellerProfileRepository.findById(sellerId)
                .orElseThrow(() -> new IllegalArgumentException("Seller profile not found: " + sellerId));
        profile.setBusinessType(businessType);
        profile.setLegalName(legalName);
        profile.setBusinessRegistrationNumber(businessRegNo);
        profile.setContactEmail(account.getContactEmail());
        profile.setContactPhone(account.getContactPhone());
        profile.setProviderSellerId(null);
        profile.setProviderSellerStatus(ProviderSellerStatus.UNREGISTERED);
        sellerProfileRepository.save(profile);

        return toResponse(payoutAccountRepository.save(account));
    }

    @Transactional
    public SellerPayoutAccountResponse review(String sellerId,
                                              String operatorId,
                                              ReviewSellerPayoutAccountRequest request) {
        SellerPayoutAccount account = payoutAccountRepository.findBySellerIdForUpdate(sellerId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout account not found: " + sellerId));
        if (account.getStatus() != SellerPayoutAccountStatus.PENDING_REVIEW) {
            throw new IllegalArgumentException("Seller payout account is not waiting for review: " + sellerId);
        }
        boolean approved = Boolean.TRUE.equals(request.getApproved());
        if (approved) {
            registerWithOnboardingGatewayIfAvailable(account);
        }
        account.setReviewedBy(defaultText(operatorId, "admin"));
        account.setReviewedAt(LocalDateTime.now());
        account.setReviewNote(defaultText(request.getNote(), Boolean.TRUE.equals(request.getApproved())
                ? "Seller payout account verified."
                : "Seller payout account rejected."));
        account.setStatus(approved ? SellerPayoutAccountStatus.VERIFIED : SellerPayoutAccountStatus.REJECTED);
        return toResponse(payoutAccountRepository.save(account));
    }

    /**
     * 토스 보안 키로 암호화된 번호를 전용 키로 다시 암호화한다.
     *
     * @return 옮겼거나 옮길 것이 없으면 true, 번호를 읽지 못해 그대로 두었으면 false
     */
    @Transactional
    public boolean reencryptAccountNumber(String sellerId) {
        SellerPayoutAccount account = payoutAccountRepository.findBySellerIdForUpdate(sellerId).orElse(null);
        if (account == null || !accountNumberCipher.isLegacy(account.getAccountNumberCiphertext())) {
            return true;
        }
        String accountNumber = accountNumberCipher.decrypt(account.getAccountNumberCiphertext());
        if (accountNumber == null) {
            return false;
        }
        account.setAccountNumberCiphertext(accountNumberCipher.encrypt(accountNumber));
        payoutAccountRepository.save(account);
        return true;
    }

    @Transactional
    public SellerPayoutAccountResponse syncForOwner(String ownerUserId, String ownerCustomerId) {
        return syncOnboardingStatus(requireSellerIdForOwner(ownerUserId, ownerCustomerId));
    }

    @Transactional
    public SellerPayoutAccountResponse syncOnboardingStatus(String sellerId) {
        SellerPayoutAccount account = payoutAccountRepository.findBySellerIdForUpdate(sellerId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout account not found: " + sellerId));
        SellerProfile seller = sellerProfileRepository.findById(sellerId)
                .orElseThrow(() -> new IllegalArgumentException("Seller profile not found: " + sellerId));
        SellerOnboardingGateway gateway = resolveOnboardingGateway();
        if (gateway == null) {
            return toResponse(account);
        }
        SellerOnboardingGateway.SellerOnboardingResult result;
        String providerSellerId = account.getProviderSellerId();
        if (providerSellerId == null || providerSellerId.isBlank()) {
            if (account.getStatus() != SellerPayoutAccountStatus.VERIFIED) {
                throw new IllegalArgumentException("운영자 검수가 끝난 정산 계좌만 지급대행에 등록할 수 있습니다.");
            }
            result = registerWithOnboardingGatewayIfAvailable(account);
        } else {
            result = gateway.getSellerStatus(providerSellerId);
            if (result == null || !result.statusConfirmed()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "지급대행 셀러 상태를 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.");
            }
            applyOnboardingResult(seller, account, result);
            sellerProfileRepository.save(seller);
            payoutAccountRepository.save(account);
        }
        return toResponse(account);
    }

    private SellerOnboardingGateway.SellerOnboardingResult registerWithOnboardingGatewayIfAvailable(
            SellerPayoutAccount account
    ) {
        SellerOnboardingGateway gateway = resolveOnboardingGateway();
        if (gateway == null) {
            return null;
        }
        SellerProfile seller = sellerProfileRepository.findById(account.getSellerId()).orElse(null);
        String plainAccountNumber = accountNumberCipher.decrypt(account.getAccountNumberCiphertext());
        if (plainAccountNumber == null || plainAccountNumber.isBlank()) {
            throw new IllegalArgumentException(
                    "저장된 계좌번호를 확인할 수 없습니다. 판매자가 계좌번호를 다시 입력해야 합니다.");
        }
        if (account.getRefSellerId() == null || account.getRefSellerId().isBlank()) {
            account.setRefSellerId(newRefSellerId());
        }
        SellerOnboardingGateway.SellerOnboardingResult result = gateway.registerSeller(
                new SellerOnboardingGateway.SellerOnboardingRequest(
                        account.getSellerId(),
                        account.getRefSellerId(),
                        account.getBusinessType() != null ? account.getBusinessType() : SellerBusinessType.INDIVIDUAL,
                        account.getLegalName() != null ? account.getLegalName() : account.getAccountHolderName(),
                        seller != null ? seller.getDisplayName() : account.getAccountHolderName(),
                        account.getBusinessRegistrationNumber(),
                        account.getContactEmail(),
                        account.getContactPhone(),
                        account.getBankCode(),
                        plainAccountNumber,
                        account.getAccountHolderName()
                )
        );
        if (result != null && result.statusConfirmed()) {
            if (result.status() == ProviderSellerStatus.REJECTED) {
                log.warn("Toss seller onboarding rejected: sellerId={}, code={}, message={}",
                        account.getSellerId(), result.errorCode(), result.errorMessage());
            }
            applyOnboardingResult(seller, account, result);
            if (seller != null) {
                sellerProfileRepository.save(seller);
            }
        }
        return result;
    }

    private void applyOnboardingResult(SellerProfile seller,
                                       SellerPayoutAccount account,
                                       SellerOnboardingGateway.SellerOnboardingResult result) {
        if (result == null) {
            return;
        }
        if (result.providerSellerId() != null && !result.providerSellerId().isBlank()) {
            account.setProviderSellerId(result.providerSellerId());
            if (seller != null) {
                seller.setProviderSellerId(result.providerSellerId());
            }
        }
        if (result.status() != null) {
            account.setProviderSellerStatus(result.status());
            if (seller != null) {
                seller.setProviderSellerStatus(result.status());
                seller.setProviderSellerSyncedAt(LocalDateTime.now());
            }
        }
    }

    private SellerOnboardingGateway resolveOnboardingGateway() {
        return onboardingGatewayProvider != null ? onboardingGatewayProvider.getIfAvailable() : null;
    }

    private ResolvedAccountMaterial resolveAccountMaterial(SubmitSellerPayoutAccountRequest request) {
        String rawAccountNumber = normalizeDigits(request.getAccountNumber());
        if (rawAccountNumber != null) {
            if (rawAccountNumber.length() < 6 || rawAccountNumber.length() > 30) {
                throw new IllegalArgumentException("계좌번호는 숫자 6~30자리로 입력해 주세요.");
            }
            String last4 = rawAccountNumber.substring(rawAccountNumber.length() - 4);
            String tokenRef = trimToNull(request.getAccountRef()) != null
                    ? request.getAccountRef().trim()
                    : "tok_" + normalizeCode(request.getBankCode()) + "_" + shortId();
            String ciphertext = accountNumberCipher.encrypt(rawAccountNumber);
            return new ResolvedAccountMaterial(tokenRef, last4, ciphertext);
        }
        if (resolveOnboardingGateway() != null) {
            throw new IllegalArgumentException(
                    "지급대행에 등록하려면 계좌번호 전체를 입력해 주세요. 끝 4자리와 계좌 참조값만으로는 등록할 수 없습니다.");
        }
        String accountRef = trimToNull(request.getAccountRef());
        String last4 = trimToNull(request.getAccountLast4());
        if (accountRef == null || last4 == null || !last4.matches("\\d{4}")) {
            throw new IllegalArgumentException("계좌번호 또는 계좌 토큰(accountRef + accountLast4)을 입력해 주세요.");
        }
        return new ResolvedAccountMaterial(accountRef, last4, null);
    }

    /** 토스가 받는 7~20자 안에서 계좌마다 겹치지 않는 값을 만든다. 판매자 정보는 담지 않는다. */
    private String newRefSellerId() {
        StringBuilder value = new StringBuilder("ES");
        while (value.length() < 20) {
            value.append(REF_SELLER_ALPHABET.charAt(SECURE_RANDOM.nextInt(REF_SELLER_ALPHABET.length())));
        }
        return value.toString();
    }

    // 프로필을 엔티티로 읽으면 계좌 잠금을 기다리는 동안 낡은 값이 남으므로 ID만 조회한다.
    private String requireSellerIdForOwner(String ownerUserId, String ownerCustomerId) {
        if (ownerUserId != null && !ownerUserId.isBlank()) {
            Optional<String> byUser = sellerProfileRepository.findSellerIdByOwnerUserId(ownerUserId);
            if (byUser.isPresent()) {
                return byUser.get();
            }
        }
        if (ownerCustomerId != null && !ownerCustomerId.isBlank()) {
            return sellerProfileRepository.findSellerIdByOwnerCustomerId(ownerCustomerId)
                    .orElseThrow(() -> new IllegalArgumentException("Seller profile has not been created for the current user."));
        }
        throw new IllegalArgumentException("Seller profile has not been created for the current user.");
    }

    private SellerPayoutAccountResponse toResponse(SellerPayoutAccount account) {
        return SellerPayoutAccountResponse.builder()
                .payoutAccountId(account.getPayoutAccountId())
                .sellerId(account.getSellerId())
                .accountRef(account.getAccountRef())
                .bankCode(account.getBankCode())
                .bankName(account.getBankName())
                .accountHolderName(account.getAccountHolderName())
                .accountLast4(account.getAccountLast4())
                .businessType(account.getBusinessType())
                .legalName(account.getLegalName())
                .businessRegistrationNumber(account.getBusinessRegistrationNumber())
                .contactEmail(account.getContactEmail())
                .contactPhone(account.getContactPhone())
                .providerSellerId(account.getProviderSellerId())
                .providerSellerStatus(account.getProviderSellerStatus())
                .status(account.getStatus())
                .reviewNote(account.getReviewNote())
                .submittedAt(account.getSubmittedAt())
                .reviewedBy(account.getReviewedBy())
                .reviewedAt(account.getReviewedAt())
                .build();
    }

    private String normalizeDigits(String value) {
        if (value == null) {
            return null;
        }
        String digits = value.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? null : digits;
    }

    private String normalizeCode(String value) {
        String cleaned = value == null ? "000" : value.replaceAll("[^a-zA-Z0-9]", "");
        return cleaned.isEmpty() ? "000" : cleaned;
    }

    private String trimToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    private String defaultText(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private String shortId() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private record ResolvedAccountMaterial(String accountRef, String accountLast4, String ciphertext) {
    }
}
