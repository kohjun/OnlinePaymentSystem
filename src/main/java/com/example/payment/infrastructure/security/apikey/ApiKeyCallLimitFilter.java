package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.booking.ApiProblemException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * REST 요청마다 키의 호출 수를 센다. 권한이 없어 거절될 요청도 센다. MCP는 도구를 부를 때 센다. 에이전트가 사유를 읽을 수
 * 있도록 HTTP 429가 아니라 도구의 오류로 알려야 하기 때문이다.
 */
@RequiredArgsConstructor
class ApiKeyCallLimitFilter extends OncePerRequestFilter {

    private final ApiKeyCallLimiter calls;
    private final ApiProblemWriter problems;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().equals("/mcp");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            calls.count((ApiKeyPrincipal) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
        } catch (ApiProblemException limited) {
            response.setHeader(HttpHeaders.RETRY_AFTER,
                    String.valueOf(limited.properties().get(ApiKeyCallLimiter.RETRY_AFTER)));
            problems.write(response, limited.code(), limited.getMessage(), limited.properties());
            return;
        }
        chain.doFilter(request, response);
    }
}
