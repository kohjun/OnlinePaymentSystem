package com.example.payment.infrastructure.security;

import com.example.payment.application.service.merchant.MerchantService;
import com.example.payment.infrastructure.tenancy.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JwtTenantAuthorizationFilterTest {

    private final MerchantService merchants = mock(MerchantService.class);
    private final JwtTenantAuthorizationFilter filter = new JwtTenantAuthorizationFilter(merchants, true, true, true);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    @Test
    void allowsMatchingTenantAndPartnerClaims() throws Exception {
        authenticate("tenant-a", "partner-a");
        TenantContext.set("tenant-a", "partner-a", "corr-1");
        AtomicBoolean invoked = new AtomicBoolean();
        MockHttpServletResponse response = execute(invoked, "/api/orders/ORD-1");

        assertTrue(invoked.get());
        assertEquals(200, response.getStatus());
    }

    @Test
    void rejectsSpoofedTenantHeaderContext() throws Exception {
        authenticate("tenant-a", "partner-a");
        TenantContext.set("tenant-b", "partner-a", "corr-1");
        AtomicBoolean invoked = new AtomicBoolean();
        MockHttpServletResponse response = execute(invoked, "/api/orders/ORD-1");

        assertFalse(invoked.get());
        assertEquals(403, response.getStatus());
        assertTrue(response.getContentAsString().contains("Tenant ownership mismatch"));
    }

    @Test
    void rejectsTokenWithoutRequiredPartnerClaim() throws Exception {
        Jwt jwt = jwt(Map.of("sub", "user-1", "tenant_id", "tenant-a"));
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        TenantContext.set("tenant-a", "partner-a", "corr-1");
        AtomicBoolean invoked = new AtomicBoolean();
        MockHttpServletResponse response = execute(invoked, "/api/orders/ORD-1");

        assertFalse(invoked.get());
        assertEquals(403, response.getStatus());
        assertTrue(response.getContentAsString().contains("missing the partner claim"));
    }

    /** 글자를 %61로 바꿔 적은 주소도 스프링은 같은 주소로 처리한다. */
    @ParameterizedTest
    @ValueSource(strings = {"/%61pi/orders/ORD-1", "/api/system/healthy", "/actuator/metrics"})
    void checksEveryAddressTheServerWouldAnswer(String path) throws Exception {
        authenticate("tenant-a", "partner-a");
        TenantContext.set("tenant-b", "partner-a", "corr-1");
        AtomicBoolean invoked = new AtomicBoolean();

        assertEquals(403, execute(invoked, path).getStatus());
        assertFalse(invoked.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/system/health", "/api/system/health/redis", "/api/system/readiness",
            "/api/payments/toss/webhooks/secret"})
    void leavesPublicAddressesOpen(String path) throws Exception {
        authenticate("tenant-a", "partner-a");
        TenantContext.set("tenant-b", "partner-a", "corr-1");
        AtomicBoolean invoked = new AtomicBoolean();

        assertEquals(200, execute(invoked, path).getStatus());
        assertTrue(invoked.get());
    }

    @ParameterizedTest
    @CsvSource({
            "GET, /api/me, true",
            "GET, /api/admin/bookings, true",
            "PUT, /api/admin/slots/slot-1, true",
            "POST, /api/admin/api-keys, true",
            "POST, /api/me, false",
            "GET, /api/me/seller-profile, false",
            "GET, /api/admin/merchants, false",
            "GET, /api/admin/bookings-export, false",
            "GET, /api/marketplace/events, false"})
    void hostedMerchantsOnlyReachTheBookingScreen(String method, String path, boolean allowed) throws Exception {
        when(merchants.isHosted("tenant-b")).thenReturn(true);
        authenticate("tenant-b", "partner-a", "ROLE_BOOKING_MANAGER", "ROLE_ADMIN");
        TenantContext.set("tenant-a", "partner-a", "corr-1");
        AtomicReference<String> tenant = new AtomicReference<>();
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setHeader("X-Tenant-Id", "tenant-a");

        filter.doFilter(new MockHttpServletRequest(method, path), response,
                (ignoredRequest, ignoredResponse) -> tenant.set(TenantContext.getTenantId()));

        assertEquals(allowed ? "tenant-b" : null, tenant.get());
        assertEquals(allowed ? 200 : 403, response.getStatus());
        assertEquals(allowed ? "tenant-b" : "tenant-a", response.getHeader("X-Tenant-Id"));
    }

    @Test
    void otherTenantsAndRolesDoNotReachTheBookingScreen() throws Exception {
        when(merchants.isHosted("tenant-b")).thenReturn(true);
        for (String[] login : new String[][]{{"tenant-c", "ROLE_BOOKING_MANAGER"}, {"tenant-b", "ROLE_ADMIN"}}) {
            authenticate(login[0], "partner-a", login[1]);
            TenantContext.set("tenant-a", "partner-a", "corr-1");
            AtomicBoolean invoked = new AtomicBoolean();

            assertEquals(403, execute(invoked, "/api/admin/bookings").getStatus(), login[0]);
            assertFalse(invoked.get(), login[0]);
        }
    }

    private MockHttpServletResponse execute(AtomicBoolean invoked, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> invoked.set(true));
        return response;
    }

    private void authenticate(String tenantId, String partnerId, String... authorities) {
        Jwt jwt = jwt(Map.of(
                "sub", "user-1",
                "tenant_id", tenantId,
                "partner_id", partnerId
        ));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList(authorities)));
    }

    private Jwt jwt(Map<String, Object> claims) {
        return new Jwt(
                "token",
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "RS256"),
                claims
        );
    }
}
