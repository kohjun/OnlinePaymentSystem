package com.example.payment.infrastructure.security.apikey;

import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import org.springframework.security.core.AuthenticatedPrincipal;

import java.util.Set;

/** 인증된 v1 API 키. 고객사와 상한은 여기서만 정해진다. */
public record ApiKeyPrincipal(String apiKeyId, String tenantId, ApiKeyKind kind, Set<ApiScope> scopes,
                              ApiKeyLimits.Limits limits) implements AuthenticatedPrincipal {

    /** 취소를 승인할 수 있는 키는 취소를 요청할 수도 있다. */
    public boolean allows(ApiScope required) {
        return scopes.contains(required)
                || (required == ApiScope.CANCELLATIONS_REQUEST && scopes.contains(ApiScope.CANCELLATIONS_APPROVE));
    }

    @Override
    public String getName() {
        return apiKeyId;
    }
}
