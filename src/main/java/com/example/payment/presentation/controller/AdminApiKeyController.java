package com.example.payment.presentation.controller;

import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import com.example.payment.infrastructure.security.apikey.ApiKeyService;
import com.example.payment.infrastructure.security.apikey.ApiKeyService.IssuedApiKey;
import com.example.payment.infrastructure.tenancy.TenantContext;
import com.example.payment.presentation.dto.request.IssueApiKeyRequest;
import com.example.payment.presentation.dto.response.ApiKeyResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** v1 API 키 관리. 키의 고객사는 로그인한 사람이 다루는 고객사이며, 다른 고객사의 키는 보이지 않는다. */
@RestController
@RequestMapping("/api/admin/api-keys")
@RequiredArgsConstructor
public class AdminApiKeyController {

    private final ApiKeyService apiKeys;
    private final AuthorizationGuard authorizationGuard;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyResponse issue(@Valid @RequestBody IssueApiKeyRequest request) {
        authorizationGuard.requireBookingManager();
        IssuedApiKey issued = apiKeys.issue(TenantContext.getTenantId(), request.name().trim(), request.kind(),
                scopes(request.scopes()), request.expiresAt() != null ? request.expiresAt().toInstant() : null, actor());
        return ApiKeyResponse.of(issued.apiKey(), issued.secret());
    }

    @GetMapping
    public List<ApiKeyResponse> list() {
        authorizationGuard.requireBookingManager();
        return apiKeys.list(TenantContext.getTenantId()).stream().map(ApiKeyResponse::of).toList();
    }

    @PostMapping("/{apiKeyId}/revoke")
    public ApiKeyResponse revoke(@PathVariable String apiKeyId) {
        authorizationGuard.requireBookingManager();
        return apiKeys.revoke(TenantContext.getTenantId(), apiKeyId, actor())
                .map(ApiKeyResponse::of)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "API 키를 찾을 수 없습니다."));
    }

    private String actor() {
        return authorizationGuard.currentPrincipal().userId();
    }

    private Set<ApiScope> scopes(Set<String> values) {
        return values.stream()
                .map(value -> ApiScope.find(value)
                        .orElseThrow(() -> new IllegalArgumentException("알 수 없는 권한입니다: " + value)))
                .collect(Collectors.toSet());
    }
}
