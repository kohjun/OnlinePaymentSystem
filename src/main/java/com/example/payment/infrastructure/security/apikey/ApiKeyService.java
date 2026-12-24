package com.example.payment.infrastructure.security.apikey;

import com.example.payment.domain.model.api.ApiKey;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.domain.repository.ApiKeyRepository;
import com.example.payment.infrastructure.security.SecurityAuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** v1 API 키의 발급, 폐기, 확인. */
@Service
public class ApiKeyService {

    private static final int SECRET_BYTES = 32;
    /** esk_server_… 또는 esk_agent_…. 유출된 키를 문자열만 보고 알아볼 수 있게 종류를 앞에 적는다. */
    private static final Pattern KEY_FORMAT = Pattern.compile("esk_(server|agent)_[A-Za-z0-9_-]{43}");
    private static final int HINT_LENGTH = 4;

    private final ApiKeyRepository apiKeys;
    private final SecurityAuditService audit;
    private final ApiKeyLimits limits;
    private final String onlyTenantId;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyService(ApiKeyRepository apiKeys,
                         SecurityAuditService audit,
                         ApiKeyLimits limits,
                         @Value("${app.tenancy.mode:DEMO}") String tenancyMode,
                         @Value("${app.tenancy.allowed-tenant-id:}") String allowedTenantId) {
        this.apiKeys = apiKeys;
        this.audit = audit;
        this.limits = limits;
        this.onlyTenantId = "SINGLE_TENANT".equalsIgnoreCase(tenancyMode.trim()) ? allowedTenantId.trim() : null;
    }

    /** @param secret 키 원문. 다시 꺼낼 방법이 없으므로 발급 응답에서만 보여준다. */
    public record IssuedApiKey(ApiKey apiKey, String secret) {
    }

    /** @throws IllegalArgumentException 이 종류의 키에 줄 수 없는 권한이거나 만료 시각이 이미 지났을 때 */
    @Transactional
    public IssuedApiKey issue(String tenantId, String name, ApiKeyKind kind, Set<ApiScope> scopes,
                              Instant expiresAt, String issuedBy) {
        if (scopes.isEmpty()) {
            throw new IllegalArgumentException("권한을 하나 이상 지정하세요.");
        }
        String refused = scopes.stream().filter(scope -> !scope.allowedFor(kind)).sorted()
                .map(ApiScope::value).collect(Collectors.joining(", "));
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException(kind + " 키에는 줄 수 없는 권한입니다: " + refused);
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new IllegalArgumentException("만료 시각은 현재보다 뒤여야 합니다.");
        }

        byte[] secretBytes = new byte[SECRET_BYTES];
        random.nextBytes(secretBytes);
        String secret = "esk_" + kind.name().toLowerCase(Locale.ROOT) + "_"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes);
        ApiKey apiKey = apiKeys.save(ApiKey.builder()
                .apiKeyId("key_" + UUID.randomUUID().toString().replace("-", ""))
                .tenantId(tenantId).name(name).kind(kind).scopes(Set.copyOf(scopes))
                .keyHash(hash(secret)).keyHint(secret.substring(secret.length() - HINT_LENGTH))
                .createdBy(issuedBy).createdAt(now)
                .expiresAt(expiresAt != null ? expiresAt.truncatedTo(ChronoUnit.MICROS) : null)
                .build());
        audit.recordGranted("API_KEY_ISSUED", "API_KEY", apiKey.getApiKeyId());
        return new IssuedApiKey(apiKey, secret);
    }

    @Transactional(readOnly = true)
    public List<ApiKey> list(String tenantId) {
        return apiKeys.findByTenantIdOrderByCreatedAtDesc(tenantId);
    }

    /** 폐기는 다음 요청부터 바로 적용된다. */
    @Transactional
    public Optional<ApiKey> revoke(String tenantId, String apiKeyId, String revokedBy) {
        Optional<ApiKey> found = apiKeys.findByTenantIdAndApiKeyId(tenantId, apiKeyId);
        found.ifPresent(apiKey -> {
            apiKey.revoke(revokedBy, Instant.now().truncatedTo(ChronoUnit.MICROS));
            audit.recordGranted("API_KEY_REVOKED", "API_KEY", apiKeyId);
        });
        return found;
    }

    /** 없는 키, 폐기되거나 만료된 키, 이 배포가 맡지 않는 고객사의 키를 구분하지 않고 비어 있는 값을 돌려준다. */
    @Transactional(readOnly = true)
    public Optional<ApiKeyPrincipal> authenticate(String presentedKey) {
        if (presentedKey == null || !KEY_FORMAT.matcher(presentedKey).matches()) {
            return Optional.empty();
        }
        return apiKeys.findByKeyHash(hash(presentedKey))
                .filter(apiKey -> apiKey.isUsableAt(Instant.now()))
                .filter(apiKey -> onlyTenantId == null || onlyTenantId.equals(apiKey.getTenantId()))
                .map(apiKey -> new ApiKeyPrincipal(apiKey.getApiKeyId(), apiKey.getTenantId(),
                        apiKey.getKind(), Set.copyOf(apiKey.getScopes()), limits.of(apiKey.getKind())));
    }

    private String hash(String secret) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java platform.", impossible);
        }
    }
}
