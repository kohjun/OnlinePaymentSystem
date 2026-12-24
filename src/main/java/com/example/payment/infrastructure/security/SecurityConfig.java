package com.example.payment.infrastructure.security;

import com.example.payment.application.service.merchant.MerchantService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    /** "예약 관리" 화면이 쓰는 주소. 예약만 맡는 사업자 계정은 관리자 주소 가운데 여기만 쓴다. */
    static final String[] BOOKING_MANAGEMENT = {
            "/api/admin/bookings/**", "/api/admin/offerings/**", "/api/admin/slots/**", "/api/admin/api-keys/**"};

    private final MockAuthenticationFilter mockAuthenticationFilter;

    @Value("${app.security.external-auth.enabled:false}")
    private boolean externalAuthEnabled;

    @Value("${app.security.local-auth.enabled:true}")
    private boolean localAuthEnabled;

    @Value("${app.security.external-auth.audience:}")
    private String externalAuthAudience;

    @Value("${app.tenancy.bind-token-claims:false}")
    private boolean bindTokenClaims;

    @Value("${app.tenancy.require-token-tenant-claim:false}")
    private boolean requireTokenTenantClaim;

    @Value("${app.tenancy.require-token-partner-claim:false}")
    private boolean requireTokenPartnerClaim;

    @Value("${app.security.mock-auth.enabled:false}")
    private boolean mockAuthEnabled;

    @Value("${app.security.cors.enabled:true}")
    private boolean corsEnabled;

    @Value("${app.security.cors.allowed-origins:}")
    private String corsAllowedOrigins;

    @Value("${app.security.cors.allowed-origin-patterns:}")
    private String corsAllowedOriginPatterns;

    @Bean
    Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter() {
        return new EverySaleJwtAuthenticationConverter(firstCsvValue(externalAuthAudience));
    }

    @Bean
    @ConditionalOnProperty(name = "app.security.external-auth.enabled", havingValue = "true")
    JwtDecoder jwtDecoder(
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuerUri) {
        Set<String> audiences = new LinkedHashSet<>(splitCsv(externalAuthAudience));
        if (audiences.isEmpty()) {
            throw new IllegalStateException("app.security.external-auth.audience is required when external auth is enabled.");
        }
        JwtDecoder decoder = JwtDecoders.fromIssuerLocation(issuerUri);
        if (!(decoder instanceof NimbusJwtDecoder nimbusJwtDecoder)) {
            throw new IllegalStateException("NimbusJwtDecoder is required for EverySale audience validation.");
        }
        OAuth2TokenValidator<Jwt> issuerValidator = JwtValidators.createDefaultWithIssuer(issuerUri);
        nimbusJwtDecoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                issuerValidator,
                new JwtAudienceValidator(audiences)
        ));
        return nimbusJwtDecoder;
    }

    @Bean
    JwtTenantAuthorizationFilter jwtTenantAuthorizationFilter(MerchantService merchants) {
        return new JwtTenantAuthorizationFilter(
                merchants,
                bindTokenClaims,
                requireTokenTenantClaim,
                requireTokenPartnerClaim
        );
    }

    @Bean
    FilterRegistrationBean<JwtTenantAuthorizationFilter> jwtTenantAuthorizationFilterRegistration(
            JwtTenantAuthorizationFilter filter) {
        FilterRegistrationBean<JwtTenantAuthorizationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        List<String> origins = splitCsv(corsAllowedOrigins);
        List<String> patterns = splitCsv(corsAllowedOriginPatterns);

        if (origins.stream().anyMatch("*"::equals)) {
            patterns = new ArrayList<>(patterns);
            origins.stream().filter("*"::equals).forEach(patterns::add);
            origins = origins.stream().filter(origin -> !"*".equals(origin)).toList();
        }

        config.setAllowedOrigins(origins);
        config.setAllowedOriginPatterns(patterns);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of(
                "Authorization",
                "Content-Type",
                "X-Tenant-Id",
                "X-Partner-Id",
                "X-Correlation-Id",
                "Idempotency-Key",
                "X-EverySale-User-Id",
                "X-EverySale-Customer-Id",
                "X-EverySale-Seller-Id",
                "X-EverySale-Roles",
                "X-User-Id",
                "X-Customer-Id",
                "X-Seller-Id",
                "X-Roles"
        ));
        config.setExposedHeaders(List.of("X-Tenant-Id", "X-Partner-Id", "X-Correlation-Id"));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http,
                                            JwtTenantAuthorizationFilter jwtTenantAuthorizationFilter) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/", "/index.html", "/shared.html", "/seller.html", "/app", "/app/**", "/*.css", "/*.js", "/*.png", "/*.ico", "/catalog/**", "/error").permitAll()
                        // 결제 페이지. 고객은 로그인하지 않고, 주소에 든 비밀값으로 예약 하나만 다룬다.
                        .requestMatchers("/pay/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/system/health", "/api/system/health/**", "/api/system/readiness", "/api/payments/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/media/product-images/**", "/api/media/listings/*/images").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers("/actuator/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/payments/toss/webhooks/**").permitAll()
                        // 회원가입과 로그인은 토큰을 받기 전에 호출하는 경로다.
                        .requestMatchers(HttpMethod.POST, "/api/auth/signup", "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/config").permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/api/marketplace/events",
                                "/api/marketplace/events/page",
                                "/api/marketplace/events/*",
                                "/api/marketplace/events/*/raffle/status",
                                "/api/marketplace/events/*/raffle/stream",
                                "/api/marketplace/events/*/auction/status",
                                "/api/marketplace/events/*/auction/stream").permitAll()
                        .requestMatchers(BOOKING_MANAGEMENT).hasAnyRole("ADMIN", "BOOKING_MANAGER")
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/system/inventory/reconcile").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/queue/clear").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/marketplace/events/*/raffle/draw", "/api/marketplace/events/*/auction/close").hasRole("ADMIN")
                        .requestMatchers("/api/reservations/system/**").hasRole("ADMIN")
                        .requestMatchers("/api/sellers/moderation/**", "/api/sellers/*/payouts/*/release").hasRole("ADMIN")
                        .requestMatchers("/api/payments/toss/**", "/api/reservations/workflows/**", "/api/reservations/customer/**", "/api/queue/**").authenticated()
                        .anyRequest().authenticated()
                );

        if (corsEnabled) {
            http.cors(cors -> cors.configurationSource(corsConfigurationSource()));
        }
        if (mockAuthEnabled) {
            http.addFilterBefore(mockAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        }
        // 자체 발급 토큰도 같은 리소스 서버 경로로 검증한다. 이 조건에
        // localAuthEnabled가 빠져 있으면 로그인해서 받은 토큰이 아무 데서도
        // 평가되지 않고, 목 인증이 모든 요청을 기본 계정으로 만들어버린다.
        // 응답은 200이라 겉으로는 정상으로 보인다.
        if (externalAuthEnabled || localAuthEnabled) {
            http.oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())));
            http.addFilterAfter(jwtTenantAuthorizationFilter, BearerTokenAuthenticationFilter.class);
        }
        return http.build();
    }

    private List<String> splitCsv(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(entry -> !entry.isEmpty())
                .toList();
    }

    private String firstCsvValue(String value) {
        List<String> values = splitCsv(value);
        return values.isEmpty() ? null : values.get(0);
    }
}
