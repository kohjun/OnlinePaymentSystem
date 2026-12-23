package com.example.payment.domain.model.api;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Set;

/** v1 API 키. 원문은 발급 응답에만 있고 여기에는 해시와 구분용 끝 네 글자만 남는다. */
@Entity
@Table(name = "api_keys")
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ApiKey {

    @Id
    @Column(name = "api_key_id")
    private String apiKeyId;

    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    @Column(nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private ApiKeyKind kind;

    @Convert(converter = ApiScopesConverter.class)
    @Column(nullable = false, updatable = false)
    private Set<ApiScope> scopes;

    @Column(name = "key_hash", nullable = false, updatable = false)
    private String keyHash;

    @Column(name = "key_hint", nullable = false, updatable = false)
    private String keyHint;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "revoked_by")
    private String revokedBy;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    public boolean isUsableAt(Instant now) {
        return revokedAt == null && (expiresAt == null || now.isBefore(expiresAt));
    }

    /** 이미 폐기한 키는 처음 폐기한 기록을 그대로 둔다. */
    public void revoke(String actor, Instant now) {
        if (revokedAt == null) {
            revokedAt = now;
            revokedBy = actor;
        }
    }
}
