package com.example.payment.infrastructure.security;

import com.example.payment.domain.model.account.UserAccount;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LocalAuthJwtConfigTest {

    /** 공개 저장소에 적혀 있던 예전 기본 서명 키. */
    private static final String PUBLISHED_SECRET = "everysale-local-development-signing-secret-change-me";

    private final LocalAuthJwtConfig config = new LocalAuthJwtConfig();

    @Test
    void withoutASecretEachProcessSignsWithItsOwnRandomKey() {
        var key = config.localAuthSigningKey(properties(""));
        JwtDecoder decoder = config.jwtDecoder(key);

        assertEquals(List.of("CUSTOMER"), decoder.decode(token(key, "CUSTOMER")).getClaimAsStringList("roles"));
        for (var other : List.of(config.localAuthSigningKey(properties("")),
                config.localAuthSigningKey(properties(PUBLISHED_SECRET)))) {
            String forged = token(other, "ADMIN");
            assertThrows(JwtException.class, () -> decoder.decode(forged));
        }
    }

    @Test
    void configuredSecretIsSharedAndMustBeLongEnough() {
        String secret = "a-configured-secret-of-32-bytes-or-more";
        String token = token(config.localAuthSigningKey(properties(secret)), "CUSTOMER");

        assertEquals("USER-1", config.jwtDecoder(config.localAuthSigningKey(properties(secret))).decode(token).getSubject());
        assertThrows(IllegalStateException.class, () -> config.localAuthSigningKey(properties("too-short")));
    }

    @Test
    void shippedDefaultsNeitherTrustIdentityHeadersNorPublishASigningKey() throws Exception {
        var defaults = new YamlPropertySourceLoader()
                .load("application", new FileSystemResource("src/main/resources/application.yml")).get(0);

        assertEquals("false", String.valueOf(defaults.getProperty("app.security.mock-auth.enabled")));
        assertEquals("CUSTOMER", String.valueOf(defaults.getProperty("app.security.mock-auth.default-roles")));
        assertEquals("${LOCAL_AUTH_JWT_SECRET:}", String.valueOf(defaults.getProperty("app.security.local-auth.jwt-secret")));
    }

    private String token(javax.crypto.spec.SecretKeySpec key, String role) {
        var account = UserAccount.builder().userId("USER-1").customerId("CUST-1").email("user@example.com").build();
        return new LocalAuthTokenService(config.localAuthJwtEncoder(key), properties("")).issue(account, List.of(role)).accessToken();
    }

    private static LocalAuthProperties properties(String secret) {
        var properties = new LocalAuthProperties();
        properties.setJwtSecret(secret);
        return properties;
    }
}
