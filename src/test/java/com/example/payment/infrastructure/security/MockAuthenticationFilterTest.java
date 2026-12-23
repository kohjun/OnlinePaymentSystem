package com.example.payment.infrastructure.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MockAuthenticationFilterTest {

    private final MockAuthenticationFilter filter = new MockAuthenticationFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/admin/operations/queues");

    @BeforeEach
    void enable() {
        ReflectionTestUtils.setField(filter, "enabled", true);
        ReflectionTestUtils.setField(filter, "defaultCustomerId", "CUST-1");
        ReflectionTestUtils.setField(filter, "defaultRoles", "CUSTOMER");
        request.addHeader("X-EverySale-Roles", "ADMIN");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "0:0:0:0:0:0:0:1", "::1"})
    void requestFromThisMachineGetsTheIdentityInItsHeaders(String address) throws Exception {
        request.setRemoteAddr(address);

        assertEquals(List.of("ROLE_ADMIN"), authenticate().getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.10", "192.168.0.20", "172.17.0.1", "2001:db8::1"})
    void requestFromAnotherMachineIsNotTrusted(String address) throws Exception {
        request.setRemoteAddr(address);

        assertNull(authenticate());
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Forwarded-For", "Forwarded", "X-Real-IP"})
    void requestRelayedByALocalProxyOrTunnelIsNotTrusted(String header) throws Exception {
        request.setRemoteAddr("127.0.0.1");
        request.addHeader(header, "for=203.0.113.10");

        assertNull(authenticate());
    }

    @Test
    void disabledFilterIgnoresIdentityHeaders() throws Exception {
        ReflectionTestUtils.setField(filter, "enabled", false);

        assertNull(authenticate());
    }

    private Authentication authenticate() throws Exception {
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        return SecurityContextHolder.getContext().getAuthentication();
    }
}
