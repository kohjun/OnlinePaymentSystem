package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.infrastructure.tenancy.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code Authorization: Bearer <키>}를 확인하고 요청의 고객사를 키의 고객사로 정한다.
 *
 * 권한은 Spring Security authority로 넘기지 않는다. 마켓 쪽 검사가 authority 이름으로 관리자를 판단하므로,
 * 키의 권한이 그쪽에서 다른 뜻으로 읽힐 여지를 없앤다.
 */
@Slf4j
@RequiredArgsConstructor
class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    private final ApiKeyService apiKeys;
    private final ApiProblemWriter problems;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<ApiKeyPrincipal> authenticated;
        try {
            authenticated = apiKeys.authenticate(bearerToken(request));
        } catch (DataAccessException | TransactionException failure) {
            log.error("API key lookup failed: correlationId={}", TenantContext.getCorrelationId(), failure);
            problems.write(response, ApiErrorCode.DATABASE_UNAVAILABLE,
                    "데이터 서비스를 일시적으로 사용할 수 없습니다.", Map.of());
            return;
        }
        if (authenticated.isEmpty()) {
            problems.write(response, ApiErrorCode.AUTHENTICATION_REQUIRED,
                    "API 키가 없거나 유효하지 않습니다.", Map.of());
            return;
        }

        ApiKeyPrincipal principal = authenticated.get();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        SecurityContextHolder.setContext(context);
        // 비우는 일은 TenantContextFilter가 요청 끝에서 한다.
        TenantContext.set(principal.tenantId(), null, TenantContext.getCorrelationId());
        MDC.put("tenantId", principal.tenantId());
        chain.doFilter(request, response);
    }

    private String bearerToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        return header != null && header.regionMatches(true, 0, BEARER, 0, BEARER.length())
                ? header.substring(BEARER.length()).trim()
                : null;
    }
}
