package com.example.payment.presentation.dto.response;

import com.example.payment.domain.model.api.ApiKey;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * @param key  키 원문. 발급 응답에만 있고 다시 조회할 수 없다
 * @param hint 어느 키인지 알아볼 수 있는 끝 네 글자
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiKeyResponse(
        String apiKeyId,
        String tenantId,
        String name,
        ApiKeyKind kind,
        List<String> scopes,
        String key,
        String hint,
        String createdBy,
        Instant createdAt,
        Instant expiresAt,
        String revokedBy,
        Instant revokedAt
) {

    public static ApiKeyResponse of(ApiKey apiKey) {
        return of(apiKey, null);
    }

    public static ApiKeyResponse of(ApiKey apiKey, String key) {
        return new ApiKeyResponse(apiKey.getApiKeyId(), apiKey.getTenantId(), apiKey.getName(), apiKey.getKind(),
                apiKey.getScopes().stream().sorted().map(ApiScope::value).toList(), key, apiKey.getKeyHint(),
                apiKey.getCreatedBy(), apiKey.getCreatedAt(), apiKey.getExpiresAt(),
                apiKey.getRevokedBy(), apiKey.getRevokedAt());
    }
}
