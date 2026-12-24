package com.example.payment.infrastructure.security;

import com.example.payment.application.service.merchant.MerchantService;
import com.example.payment.infrastructure.tenancy.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;

/**
 * 로그인 토큰의 고객사와 요청의 고객사를 맞춘다.
 *
 * 한 고객사로 고정한 배포에서는 요청의 고객사가 언제나 그 고객사다. 관리자가 등록한 다른 사업자의 예약 담당자는
 * 토큰에 적힌 사업자로 바꿔 들여보내되, 예약 관리와 로그인 확인만 쓰게 한다.
 */
public class JwtTenantAuthorizationFilter extends OncePerRequestFilter {

    static final String[] TENANT_CLAIMS = {"tenantId", "tenant_id", "tid"};

    /** 주소의 글자를 %61처럼 바꿔 적어도 같은 주소로 본다. 문자열로 비교하면 검사를 피해 갈 수 있다. */
    private static final RequestMatcher API = path("/api/**");
    private static final RequestMatcher PUBLIC = new OrRequestMatcher(
            path("/api/system/health/**"), path("/api/system/readiness"), path("/api/payments/toss/webhooks/**"));
    private static final RequestMatcher MERCHANT_SCREEN = new OrRequestMatcher(
            path(SecurityConfig.BOOKING_MANAGEMENT),
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/me"));

    private final MerchantService merchants;
    private final boolean enabled;
    private final boolean requireTenantClaim;
    private final boolean requirePartnerClaim;

    public JwtTenantAuthorizationFilter(MerchantService merchants,
                                        boolean enabled,
                                        boolean requireTenantClaim,
                                        boolean requirePartnerClaim) {
        this.merchants = merchants;
        this.enabled = enabled;
        this.requireTenantClaim = requireTenantClaim;
        this.requirePartnerClaim = requirePartnerClaim;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!enabled || PUBLIC.matches(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            filterChain.doFilter(request, response);
            return;
        }

        String tokenTenantId = firstText(jwt, TENANT_CLAIMS);
        String tokenPartnerId = firstText(jwt, "partnerId", "partner_id", "pid", "merchant_id");
        boolean api = API.matches(request);
        if (api && requireTenantClaim && tokenTenantId == null) {
            writeForbidden(response, "Authenticated token is missing the tenant claim.");
            return;
        }
        if (api && requirePartnerClaim && tokenPartnerId == null) {
            writeForbidden(response, "Authenticated token is missing the partner claim.");
            return;
        }
        if (tokenTenantId != null && !tokenTenantId.equals(TenantContext.getTenantId())
                && !enterMerchant(request, response, authentication, tokenTenantId)) {
            writeForbidden(response, "Tenant ownership mismatch.");
            return;
        }
        if (tokenPartnerId != null && !tokenPartnerId.equals(TenantContext.getPartnerId())) {
            writeForbidden(response, "Partner ownership mismatch.");
            return;
        }

        filterChain.doFilter(request, response);
    }

    /** @return 요청의 고객사를 토큰의 사업자로 바꿨으면 true */
    private boolean enterMerchant(HttpServletRequest request, HttpServletResponse response,
                                  Authentication authentication, String tokenTenantId) {
        if (!MERCHANT_SCREEN.matches(request)
                || authentication.getAuthorities().stream()
                        .noneMatch(authority -> AuthorizationGuard.BOOKING_MANAGER.equals(authority.getAuthority()))
                || !merchants.isHosted(tokenTenantId)) {
            return false;
        }
        // 비우는 일은 TenantContextFilter가 요청 끝에서 한다.
        TenantContext.set(tokenTenantId, TenantContext.getPartnerId(), TenantContext.getCorrelationId());
        MDC.put("tenantId", tokenTenantId);
        if (response.containsHeader("X-Tenant-Id")) {
            response.setHeader("X-Tenant-Id", tokenTenantId);
        }
        return true;
    }

    private static RequestMatcher path(String... patterns) {
        return new OrRequestMatcher(Arrays.stream(patterns)
                .<RequestMatcher>map(PathPatternRequestMatcher.withDefaults()::matcher).toList());
    }

    private String firstText(Jwt jwt, String... names) {
        for (String name : names) {
            Object value = jwt.getClaims().get(name);
            if (value != null && !value.toString().isBlank()) {
                return value.toString().trim();
            }
        }
        return null;
    }

    private void writeForbidden(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"status\":\"FAILED\",\"message\":\"" + message + "\"}");
    }
}
