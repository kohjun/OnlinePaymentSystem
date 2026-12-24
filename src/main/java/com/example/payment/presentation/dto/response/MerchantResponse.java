package com.example.payment.presentation.dto.response;

import com.example.payment.domain.model.merchant.Merchant;
import com.example.payment.domain.model.merchant.MerchantStatus;

import java.time.Instant;

public record MerchantResponse(String tenantId, String name, MerchantStatus status, Instant createdAt) {

    public static MerchantResponse of(Merchant merchant) {
        return new MerchantResponse(merchant.getTenantId(), merchant.getName(), merchant.getStatus(),
                merchant.getCreatedAt());
    }
}
