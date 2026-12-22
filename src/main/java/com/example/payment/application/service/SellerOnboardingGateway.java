package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerBusinessType;

public interface SellerOnboardingGateway {

    boolean supports(String provider);

    SellerOnboardingResult registerSeller(SellerOnboardingRequest request);

    SellerOnboardingResult getSellerStatus(String providerSellerId);

    record SellerOnboardingRequest(
            String sellerId,
            String refSellerId,
            SellerBusinessType businessType,
            String legalName,
            String businessName,
            String businessRegistrationNumber,
            String email,
            String phone,
            String bankCode,
            String accountNumber,
            String holderName
    ) {
    }

    record SellerOnboardingResult(
            boolean success,
            String provider,
            String providerSellerId,
            String refSellerId,
            ProviderSellerStatus status,
            String errorCode,
            String errorMessage
    ) {
        /** 제공자가 실제로 답한 상태인지. 통신 실패나 조회 오류는 심사 결과가 아니다. */
        public boolean statusConfirmed() {
            return success || status == ProviderSellerStatus.REJECTED;
        }
    }
}
