package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.SecurityAuditService;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

import java.util.Map;

/**
 * {@code /api/v1/**}와 {@code /mcp}는 API 키로만 들어온다. 마켓의 로그인 토큰이나 목 인증은 여기서 통하지 않고,
 * API 키는 마켓 API에서 통하지 않는다.
 */
@Configuration
@EnableConfigurationProperties(ApiKeyLimits.class)
public class ApiV1SecurityConfig {

    @Bean
    @Order(1)
    SecurityFilterChain apiV1SecurityFilterChain(HttpSecurity http, ApiKeyService apiKeys, ApiKeyCallLimiter calls,
                                                 ApiProblemWriter problems, SecurityAuditService audit) throws Exception {
        return http.securityMatcher("/api/v1/**", "/mcp")
                .csrf(AbstractHttpConfigurer::disable)
                // 키를 브라우저에 두지 않으므로 다른 출처의 호출을 허용하지 않는다.
                .cors(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ApiKeyAuthenticationFilter(apiKeys, problems), AnonymousAuthenticationFilter.class)
                .addFilterAfter(new ApiKeyCallLimitFilter(calls, problems), ApiKeyAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.GET, "/api/v1/slots", "/api/v1/slots/{slotId}",
                                "/api/v1/slots/{slotId}/units").access(scope(ApiScope.SLOTS_READ))
                        .requestMatchers(HttpMethod.PUT, "/api/v1/slots/{slotId}",
                                "/api/v1/offerings/{offeringId}").access(scope(ApiScope.CATALOG_WRITE))
                        .requestMatchers(HttpMethod.GET, "/api/v1/bookings", "/api/v1/bookings/{bookingId}")
                        .access(scope(ApiScope.BOOKINGS_READ))
                        .requestMatchers(HttpMethod.POST, "/api/v1/bookings", "/api/v1/bookings/{bookingId}/checkout",
                                "/api/v1/bookings/{bookingId}/release")
                        .access(scope(ApiScope.BOOKINGS_WRITE))
                        .requestMatchers(HttpMethod.POST, "/api/v1/bookings/{bookingId}/cancellation")
                        .access(scope(ApiScope.CANCELLATIONS_REQUEST))
                        .requestMatchers(HttpMethod.POST, "/api/v1/bookings/{bookingId}/cancellation/approve",
                                "/api/v1/bookings/{bookingId}/cancellation/reject")
                        .access(scope(ApiScope.CANCELLATIONS_APPROVE))
                        // 도구마다 필요한 권한이 달라 McpTools가 확인한다.
                        .requestMatchers("/mcp").authenticated()
                        // 권한을 정하지 않은 주소는 열리지 않는다. 새 주소는 위에 권한과 함께 추가한다.
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors.accessDeniedHandler(deniedHandler(problems, audit)))
                .build();
    }

    private static AuthorizationManager<RequestAuthorizationContext> scope(ApiScope required) {
        return (authentication, context) -> new ScopeDecision(
                authentication.get().getPrincipal() instanceof ApiKeyPrincipal key && key.allows(required), required);
    }

    private static AccessDeniedHandler deniedHandler(ApiProblemWriter problems, SecurityAuditService audit) {
        return (request, response, denied) -> {
            if (denied instanceof AuthorizationDeniedException failure
                    && failure.getAuthorizationResult() instanceof ScopeDecision decision) {
                String required = decision.required().value();
                audit.recordDenied("API_SCOPE", "API", request.getRequestURI(), "Missing scope: " + required);
                problems.write(response, ApiErrorCode.ACCESS_DENIED,
                        "이 키에는 필요한 권한이 없습니다: " + required, Map.of("requiredScope", required));
                return;
            }
            problems.write(response, ApiErrorCode.RESOURCE_NOT_FOUND,
                    "v1 API에 없는 주소이거나 지원하지 않는 방식입니다.", Map.of());
        };
    }

    private static final class ScopeDecision extends AuthorizationDecision {

        private final ApiScope required;

        private ScopeDecision(boolean granted, ApiScope required) {
            super(granted);
            this.required = required;
        }

        private ApiScope required() {
            return required;
        }
    }
}
