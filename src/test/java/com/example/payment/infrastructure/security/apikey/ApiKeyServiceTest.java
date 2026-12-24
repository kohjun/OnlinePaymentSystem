package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.merchant.MerchantService;
import com.example.payment.domain.model.api.ApiKey;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.domain.model.merchant.Merchant;
import com.example.payment.domain.model.merchant.MerchantStatus;
import com.example.payment.domain.repository.ApiKeyRepository;
import com.example.payment.domain.repository.MerchantRepository;
import com.example.payment.infrastructure.security.SecurityAuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiKeyServiceTest {

    private static final ApiKeyLimits.Limits SERVER_LIMITS = new ApiKeyLimits.Limits(1200, 200);
    private static final ApiKeyLimits.Limits AGENT_LIMITS = new ApiKeyLimits.Limits(300, 20);

    private final ApiKeyRepository repository = mock(ApiKeyRepository.class);
    private final MerchantRepository merchants = mock(MerchantRepository.class);
    private final Map<String, ApiKey> stored = new HashMap<>();

    @BeforeEach
    void storeInMemory() {
        when(repository.save(any())).thenAnswer(call -> {
            ApiKey apiKey = call.getArgument(0);
            stored.put(apiKey.getKeyHash(), apiKey);
            return apiKey;
        });
        when(repository.findByKeyHash(anyString())).thenAnswer(call -> Optional.ofNullable(stored.get(call.<String>getArgument(0))));
    }

    @Test
    void keyIsStoredOnlyAsAHashAndIdentifiesItsTenant() {
        ApiKeyService service = service("DEMO", "");
        var issued = service.issue("tenant-a", "서버", ApiKeyKind.SERVER, Set.of(ApiScope.CATALOG_WRITE), null, "admin");

        assertFalse(stored.containsKey(issued.secret()));
        assertEquals(64, issued.apiKey().getKeyHash().length());
        assertTrue(issued.secret().startsWith("esk_server_"));
        ApiKeyPrincipal principal = service.authenticate(issued.secret()).orElseThrow();
        assertEquals("tenant-a", principal.tenantId());
        assertEquals(Set.of(ApiScope.CATALOG_WRITE), principal.scopes());
        assertTrue(service.authenticate(issued.secret() + "x").isEmpty());
        assertTrue(service.authenticate(null).isEmpty());
    }

    @Test
    void agentKeysCannotHoldMerchantScopes() {
        ApiKeyService service = service("DEMO", "");

        for (ApiScope scope : Set.of(ApiScope.CATALOG_WRITE, ApiScope.CANCELLATIONS_APPROVE)) {
            assertThrows(IllegalArgumentException.class, () -> service.issue(
                    "tenant-a", "에이전트", ApiKeyKind.AGENT, Set.of(ApiScope.SLOTS_READ, scope), null, "admin"));
        }
        assertThrows(IllegalArgumentException.class, () -> service.issue(
                "tenant-a", "빈 키", ApiKeyKind.AGENT, Set.of(), null, "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.issue(
                "tenant-a", "지난 키", ApiKeyKind.AGENT, Set.of(ApiScope.SLOTS_READ), Instant.now(), "admin"));
        verify(repository, never()).save(any());
    }

    @Test
    void singleTenantDeploymentRefusesKeysOfOtherTenants() {
        String foreign = service("DEMO", "").issue(
                "tenant-b", "서버", ApiKeyKind.SERVER, Set.of(ApiScope.SLOTS_READ), null, "admin").secret();

        assertTrue(service("SINGLE_TENANT", "tenant-a").authenticate(foreign).isEmpty());
        assertTrue(service("SINGLE_TENANT", "tenant-b").authenticate(foreign).isPresent());
        // 고객사를 정하지 않은 단일 고객사 배포에서는 어떤 키도 통하지 않는다.
        assertTrue(service("SINGLE_TENANT", "").authenticate(foreign).isEmpty());
    }

    @Test
    void registeredMerchantsUseTheirKeysUntilTheyAreSuspended() {
        String secret = service("DEMO", "").issue(
                "tenant-b", "서버", ApiKeyKind.SERVER, Set.of(ApiScope.SLOTS_READ), null, "admin").secret();

        register("tenant-b", MerchantStatus.ACTIVE);
        assertEquals("tenant-b", service("SINGLE_TENANT", "tenant-a").authenticate(secret).orElseThrow().tenantId());
        register("tenant-b", MerchantStatus.SUSPENDED);
        assertTrue(service("SINGLE_TENANT", "tenant-a").authenticate(secret).isEmpty());
        assertTrue(service("DEMO", "").authenticate(secret).isEmpty());
    }

    @Test
    void limitsFollowTheKindOfTheKey() {
        ApiKeyService service = service("DEMO", "");
        String server = service.issue("tenant-a", "서버", ApiKeyKind.SERVER, Set.of(ApiScope.SLOTS_READ), null, "admin").secret();
        String agent = service.issue("tenant-a", "에이전트", ApiKeyKind.AGENT, Set.of(ApiScope.SLOTS_READ), null, "admin").secret();

        assertEquals(SERVER_LIMITS, service.authenticate(server).orElseThrow().limits());
        assertEquals(AGENT_LIMITS, service.authenticate(agent).orElseThrow().limits());
    }

    private ApiKeyService service(String mode, String allowedTenant) {
        return new ApiKeyService(repository, mock(SecurityAuditService.class), new ApiKeyLimits(SERVER_LIMITS, AGENT_LIMITS),
                new MerchantService(merchants, mock(SecurityAuditService.class), mode, allowedTenant, "tenant-default"));
    }

    private void register(String tenantId, MerchantStatus status) {
        when(merchants.findById(tenantId)).thenReturn(Optional.of(
                Merchant.builder().tenantId(tenantId).name("공방").status(status).build()));
    }
}
