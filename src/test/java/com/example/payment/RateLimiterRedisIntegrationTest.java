package com.example.payment;

import com.example.payment.infrastructure.persistence.redis.config.RedisConfig;
import com.example.payment.infrastructure.util.RateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 만료 없는 카운터가 남아도 요청 제한이 스스로 풀리는지 실제 Redis에서 확인한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class RateLimiterRedisIntegrationTest {

    private static final String GLOBAL_KEY = "ratelimit:global";
    private static final String CLIENT_KEY = "ratelimit:client:CUST-1";

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private AnnotationConfigApplicationContext context;
    private RateLimiter limiter;

    @BeforeEach
    void connect() throws Exception {
        redis("FLUSHALL");
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "spring.data.redis.host", REDIS.getHost(),
                "spring.data.redis.port", REDIS.getMappedPort(6379),
                "spring.data.redis.timeout", 1000,
                "app.rate-limit.client-window-seconds", 2,
                "app.rate-limit.client-max-requests", 3,
                "app.rate-limit.fail-closed", true)));
        context.registerBean(PropertySourcesPlaceholderConfigurer.class);
        context.register(RedisConfig.class, RateLimiter.class);
        context.refresh();
        limiter = context.getBean(RateLimiter.class);
    }

    @AfterEach
    void disconnect() {
        context.close();
    }

    @Test
    void countersLeftWithoutExpiryAboveTheLimitRecoverByThemselves() throws Exception {
        redis("SET", GLOBAL_KEY, "5000");
        redis("SET", CLIENT_KEY, "5000");
        assertEquals("-1", redis("PTTL", GLOBAL_KEY));

        assertFalse(limiter.allowRequest("CUST-1"));
        assertTrue(Long.parseLong(redis("PTTL", GLOBAL_KEY)) != -1, "The stuck global counter must get an expiry");

        Thread.sleep(1100);
        assertFalse(limiter.allowRequest("CUST-1"));
        assertTrue(limiter.allowRequest("CUST-2"));

        Thread.sleep(2100);
        assertTrue(limiter.allowRequest("CUST-1"));
    }

    @Test
    void clientWindowStartsAtTheFirstRequestAndIsNotExtended() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.allowRequest("CUST-1"));
        }
        assertFalse(limiter.allowRequest("CUST-1"));
        assertTrue(limiter.allowRequest("CUST-2"));

        Thread.sleep(1200);
        assertFalse(limiter.allowRequest("CUST-1"));
        long remaining = Long.parseLong(redis("PTTL", CLIENT_KEY));
        assertTrue(remaining > 0 && remaining < 1000, "remaining=" + remaining);
    }

    private static String redis(String... command) throws Exception {
        String[] cli = new String[command.length + 1];
        cli[0] = "redis-cli";
        System.arraycopy(command, 0, cli, 1, command.length);
        return REDIS.execInContainer(cli).getStdout().trim();
    }
}
