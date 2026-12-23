package com.example.payment.infrastructure.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * 자체 발급 토큰의 서명과 검증.
 *
 * 발급기와 검증기가 같은 비밀키를 공유한다. 발급과 검증이 한 프로세스 안에
 * 있으므로 대칭키로 충분하다.
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "app.security.local-auth.enabled", havingValue = "true", matchIfMissing = true)
public class LocalAuthJwtConfig {

    /** HMAC-SHA256 서명에 필요한 최소 키 길이. */
    private static final int MINIMUM_SECRET_BYTES = 32;

    /**
     * 비밀키를 정하지 않으면 실행할 때마다 새로 만든다. 저장소에 적힌 기본값을 쓰면 누구나 관리자 권한이 든
     * 토큰을 서명할 수 있다.
     */
    @Bean
    SecretKeySpec localAuthSigningKey(LocalAuthProperties properties) {
        String secret = properties.getJwtSecret();
        if (secret == null || secret.isBlank()) {
            byte[] generated = new byte[MINIMUM_SECRET_BYTES];
            new SecureRandom().nextBytes(generated);
            log.warn("LOCAL_AUTH_JWT_SECRET is not set. Using a random signing key: sign-ins end when this process stops "
                    + "and are not shared with other instances.");
            return new SecretKeySpec(generated, "HmacSHA256");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MINIMUM_SECRET_BYTES) {
            throw new IllegalStateException(
                    "app.security.local-auth.jwt-secret must be at least " + MINIMUM_SECRET_BYTES
                            + " bytes. Set LOCAL_AUTH_JWT_SECRET to a random value.");
        }
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    public JwtEncoder localAuthJwtEncoder(SecretKeySpec localAuthSigningKey) {
        JWKSource<SecurityContext> jwkSource = new ImmutableSecret<>(localAuthSigningKey);
        return new NimbusJwtEncoder(jwkSource);
    }

    /**
     * 자체 발급 토큰 검증기.
     *
     * 외부 인증이 켜져 있으면 만들지 않는다. SecurityConfig가 OIDC 발급자용
     * 디코더를 이미 등록하고 있어, 둘이 공존하면 어느 발급자를 신뢰하는지
     * 모호해지고 빈 충돌도 난다.
     */
    @Bean
    @ConditionalOnProperty(name = "app.security.external-auth.enabled", havingValue = "false", matchIfMissing = true)
    public JwtDecoder jwtDecoder(SecretKeySpec localAuthSigningKey) {
        return NimbusJwtDecoder.withSecretKey(localAuthSigningKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
