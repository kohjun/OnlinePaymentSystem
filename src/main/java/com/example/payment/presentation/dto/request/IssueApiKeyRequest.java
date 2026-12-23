package com.example.payment.presentation.dto.request;

import com.example.payment.domain.model.api.ApiKeyKind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.Set;

/** @param expiresAt 생략하면 폐기할 때까지 쓸 수 있다 */
public record IssueApiKeyRequest(
        @NotBlank(message = "키의 용도를 알아볼 수 있는 이름을 적어 주세요.")
        @Size(max = 100, message = "이름은 100자까지입니다.") String name,
        @NotNull(message = "SERVER 또는 AGENT여야 합니다.") ApiKeyKind kind,
        @NotEmpty(message = "권한을 하나 이상 지정하세요.") Set<String> scopes,
        OffsetDateTime expiresAt
) {
}
