package com.example.payment.infrastructure.security.apikey;

import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import org.springframework.security.core.AuthenticatedPrincipal;

import java.util.Set;

/** 인증된 v1 API 키. 고객사는 여기서만 정해진다. */
public record ApiKeyPrincipal(String apiKeyId, String tenantId, ApiKeyKind kind, Set<ApiScope> scopes)
        implements AuthenticatedPrincipal {

    @Override
    public String getName() {
        return apiKeyId;
    }
}
