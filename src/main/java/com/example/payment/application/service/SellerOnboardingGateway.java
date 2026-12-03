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
    }
}
