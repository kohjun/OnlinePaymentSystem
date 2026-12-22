package com.example.payment;

import com.example.payment.infrastructure.persistence.redis.config.RedisConfig;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationRejectedException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.infrastructure.util.ResourceReservationUnreachableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 실제 Redis와 운영 클라이언트 설정(REJECT_COMMANDS)에서 실패가 어떤 예외로 오는지 확인한다.
 * 다른 테스트가 공유하는 Redis를 끊지 않도록 전용 컨테이너를 쓴다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class RedisFailureClassificationIntegrationTest {

    private static final String KEY = "inventory:PROD";

    @Container
    private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private AnnotationConfigApplicationContext context;
    private ResourceReservationService resources;

    @BeforeEach
    void connect() {
        context = connectTo(redis.getHost(), redis.getMappedPort(6379));
        resources = context.getBean(ResourceReservationService.class);
        resources.initializeResource(KEY, 5, 5);
    }

    @AfterEach
    void disconnect() {
        context.close();
    }

    @Test
    void scriptErrorIsRejected() {
        var release = assertThrows(ResourceReservationRejectedException.class,
                () -> resources.releaseResource(KEY, 1, "UNKNOWN"));
        assertTrue(release.getMessage().contains("RESERVATION_NOT_FOUND"), release.getMessage());
        assertThrows(ResourceReservationRejectedException.class,
                () -> resources.restoreConfirmedResource("inventory:MISSING", 1, "OP-1"));
    }

    @Test
    void errorReplyIsNeitherRejectedNorUnreachable() throws Exception {
        redis.execInContainer("redis-cli", "SET", "inventory:BROKEN", "not-a-hash");

        var failure = assertThrowsExactly(ResourceReservationInfrastructureException.class,
                () -> resources.releaseResource("inventory:BROKEN", 1, "HOLD-1"));

        // 끊긴 연결과 같은 예외 이름이라 원인까지 봐야 구분된다.
        assertInstanceOf(RedisSystemException.class, failure.getCause());
    }

    @Test
    void restoreThatStoppedOnAnErrorReplyIsAppliedOnceItCanRun() throws Exception {
        redis.execInContainer("redis-cli", "SET", "inventory:BROKEN", "not-a-hash");
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThrowsExactly(ResourceReservationInfrastructureException.class,
                    () -> resources.restoreConfirmedResource("inventory:BROKEN", 1, "OP-1"));
        }

        redis.execInContainer("redis-cli", "DEL", "inventory:BROKEN");
        resources.initializeResource("inventory:BROKEN", 5, 3);
        for (int attempt = 0; attempt < 2; attempt++) {
            resources.restoreConfirmedResource("inventory:BROKEN", 1, "OP-1");
            assertEquals("4", String.valueOf(resources.getResourceStatus("inventory:BROKEN").get("available")));
        }
    }

    @Test
    void unansweredCommandIsUnreachable() {
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            assertUnreachable(QueryTimeoutException.class, () -> resources.releaseResource(KEY, 1, "HOLD-1"));
            assertUnreachable(QueryTimeoutException.class, () -> resources.restoreConfirmedResource(KEY, 1, "OP-1"));
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }

    @Test
    void lostConnectionIsUnreachable() throws Exception {
        redis.getDockerClient().killContainerCmd(redis.getContainerId()).exec();
        Thread.sleep(500);

        assertUnreachable(RedisSystemException.class, () -> resources.releaseResource(KEY, 1, "HOLD-1"));
        assertUnreachable(RedisSystemException.class, () -> resources.restoreConfirmedResource(KEY, 1, "OP-1"));
    }

    @Test
    void refusedConnectionIsUnreachable() {
        try (var neverConnected = connectTo("127.0.0.1", 1)) {
            var service = neverConnected.getBean(ResourceReservationService.class);
            assertUnreachable(RedisConnectionFailureException.class, () -> service.releaseResource(KEY, 1, "HOLD-1"));
        }
    }

    private void assertUnreachable(Class<? extends Exception> expectedCause, Executable call) {
        var failure = assertThrows(ResourceReservationUnreachableException.class, call);
        assertInstanceOf(expectedCause, failure.getCause());
    }

    private AnnotationConfigApplicationContext connectTo(String host, int port) {
        var created = new AnnotationConfigApplicationContext();
        created.getEnvironment().getPropertySources().addFirst(new MapPropertySource("redis", Map.of(
                "spring.data.redis.host", host,
                "spring.data.redis.port", port,
                "spring.data.redis.timeout", 1000)));
        created.registerBean(PropertySourcesPlaceholderConfigurer.class);
        created.register(RedisConfig.class, ResourceReservationService.class);
        created.refresh();
        return created;
    }
}
