package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.scheduler.InventoryReconciliationJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis가 늦게 응답하거나 꺼져서 선점 결과를 모를 때도 Redis 수량이 새지 않아야 한다.
 *
 * Redis를 멈추고 내리므로 다른 테스트와 컨테이너를 나누지 않는다. DB도 따로 써야 다른 컨텍스트의 대사 작업이
 * 여기서 남긴 기록을 먼저 처리하지 않는다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.data.redis.timeout=1000",
        "spring.datasource.hikari.maximum-pool-size=" + InventoryHoldRedisOutageIntegrationTest.DATABASE_POOL,
        "spring.datasource.hikari.connection-timeout=5000",
        // 대사 작업은 테스트가 직접 부른다.
        "app.inventory.reconciliation.enabled=true",
        "app.inventory.reconciliation.fixed-delay-ms=3600000"
})
@DirtiesContext
class InventoryHoldRedisOutageIntegrationTest {

    static final int DATABASE_POOL = 4;
    private static final String PRODUCT = "AUCTION-ROLEX";
    private static final String KEY = "inventory:" + PRODUCT;
    // AOF를 켜서 다시 올려도 재고가 남게 한다.
    private static final String REDIS_SERVER = "docker-entrypoint.sh redis-server --appendonly yes";

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            // redis-server만 내렸다 올릴 수 있게 컨테이너와 포트는 유지한다.
            .withCreateContainerCmdModifier(command -> command.withEntrypoint("sh", "-c")
                    .withCmd(REDIS_SERVER + " & wait \"$!\"; exec sleep infinity"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void registerContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired private InventoryHoldService holds;
    @Autowired private InventorySyncIssueService issues;
    @Autowired private InventoryReconciliationJob reconciliation;
    @Autowired private ResourceReservationService resources;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JdbcTemplate jdbc;

    private final String reservationId = "HOLD-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void oneItemInStock() {
        jdbc.update("delete from inventory_sync_issues");
        jdbc.update("update inventory set total_quantity = 1, available_quantity = 1, reserved_quantity = 0 where product_id = ?", PRODUCT);
        resources.initializeResource(KEY, 1, 1);
        // 스크립트가 Redis에 올라가 있어야 응답을 놓친 선점이 실제로 늦게 실행된다.
        resources.reserveResource(KEY, 1, Duration.ofMinutes(1), "WARM-" + reservationId);
        resources.releaseResource(KEY, 1, "WARM-" + reservationId);
    }

    @Test
    void reservationThatRunsAfterTheClientGaveUpIsReturned() {
        pauseRedis();
        try {
            assertThrows(ResourceReservationInfrastructureException.class, () -> hold(reservationId));
            // 반환도 시간 안에 끝나지 않았으므로 기록이 남는다.
            await().untilAsserted(() -> assertEquals(List.of("PENDING"), rollbackIssues()));
        } finally {
            resumeRedis();
        }

        await().untilAsserted(() -> assertEquals("CANCELLED", reservationField("status")));
        assertEquals(KEY, reservationField("product_id"), "선점이 늦게라도 실행돼야 이 테스트가 의미 있다");
        assertStockIsUntouched();

        reconciliation.reconcileInventoryCounters();

        assertEquals(List.of("RESOLVED"), rollbackIssues());
        assertStockIsUntouched();
    }

    @Test
    void redisRestartLeavesNoFailedIssueAndNoLostStock() throws Exception {
        stopRedis();
        try {
            assertThrows(ResourceReservationInfrastructureException.class, () -> hold(reservationId));
            await().untilAsserted(() -> assertEquals(List.of("PENDING"), rollbackIssues()));
        } finally {
            startRedis();
        }

        reconciliation.reconcileInventoryCounters();

        assertEquals(List.of("RESOLVED"), rollbackIssues());
        assertStockIsUntouched();

        resources.reserveResource(KEY, 1, Duration.ofMinutes(1), "NEXT-" + reservationId);
        assertRedisStock(0, 1);
    }

    @Test
    void reservationThatArrivesAfterItsCancellationIsRejected() {
        assertFalse(resources.releaseUncertainResource(KEY, 1, reservationId));

        assertThrows(ResourceReservationInfrastructureException.class,
                () -> resources.reserveResource(KEY, 1, Duration.ofMinutes(1), reservationId));

        assertStockIsUntouched();
        Long markerSeconds = redis.getExpire("inventory:reservation:" + reservationId);
        assertTrue(markerSeconds > 0, "취소 표시는 만료돼야 한다: " + markerSeconds);
        assertTrue(resources.releaseUncertainResource(KEY, 1, reservationId));
        assertStockIsUntouched();
    }

    @Test
    void committedReleaseOfAMissingReservationKeepsFailing() {
        // 커밋된 선점이 Redis에 없는 것은 이상이다. 취소 표시를 남기면 다음 시도가 성공으로 바뀌어 이를 가린다.
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThrows(ResourceReservationInfrastructureException.class,
                    () -> resources.releaseResource(KEY, 1, reservationId));
        }
    }

    @Test
    void recordedReservationIsReturnedByReconciliation() {
        resources.reserveResource(KEY, 1, Duration.ofMinutes(1), reservationId);
        issues.record(reservationId, PRODUCT, 1, "ROLLBACK_RELEASE_REQUIRED", null);
        assertRedisStock(0, 1);

        reconciliation.reconcileInventoryCounters();

        assertEquals(List.of("RESOLVED"), rollbackIssues());
        assertStockIsUntouched();
    }

    @Test
    void outageWithMoreCheckoutsThanDatabaseConnectionsRecordsEveryHold() {
        int checkouts = DATABASE_POOL * 2;
        ExecutorService customers = Executors.newFixedThreadPool(checkouts);
        pauseRedis();
        try {
            var attempts = IntStream.range(0, checkouts)
                    .mapToObj(i -> CompletableFuture.runAsync(() ->
                            assertThrows(ResourceReservationInfrastructureException.class,
                                    () -> hold(reservationId + "-" + i)), customers))
                    .toList();
            attempts.forEach(CompletableFuture::join);
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertEquals(checkouts, rollbackIssues().size()));
        } finally {
            resumeRedis();
            customers.shutdownNow();
        }

        reconciliation.reconcileInventoryCounters();

        assertEquals(List.of("RESOLVED"), rollbackIssues().stream().distinct().toList());
        assertStockIsUntouched();
    }

    private void hold(String id) {
        holds.hold(id, PRODUCT, "CUST-" + id, 1, LocalDateTime.now().plusMinutes(10),
                "AUCTION_WINNER", "AUCTION_SETTLEMENT", id);
    }

    private List<String> rollbackIssues() {
        return jdbc.queryForList("select status from inventory_sync_issues "
                + "where issue_type = 'ROLLBACK_RELEASE_REQUIRED' and reservation_id like ?", String.class, reservationId + "%");
    }

    private Object reservationField(String field) {
        return redis.opsForHash().get("inventory:reservation:" + reservationId, field);
    }

    private void assertStockIsUntouched() {
        assertRedisStock(1, 0);
        assertEquals(1, jdbc.queryForObject("select available_quantity from inventory where product_id = ?", Integer.class, PRODUCT));
        assertEquals(0, jdbc.queryForObject("select count(*) from inventory_reservations where reservation_id like ?",
                Integer.class, reservationId + "%"));
    }

    private void assertRedisStock(int available, int reserved) {
        var stock = resources.getResourceStatus(KEY);
        assertEquals(available + "/" + reserved, stock.get("available") + "/" + stock.get("reserved"), "available/reserved");
    }

    private static void pauseRedis() {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
    }

    private void resumeRedis() {
        REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        awaitRedis();
    }

    private static void stopRedis() throws Exception {
        REDIS.execInContainer("redis-cli", "shutdown");
        await().until(() -> !REDIS.execInContainer("redis-cli", "ping").getStdout().contains("PONG"));
    }

    private void startRedis() throws Exception {
        REDIS.execInContainer("sh", "-c", REDIS_SERVER + " --daemonize yes");
        awaitRedis();
    }

    private void awaitRedis() {
        await().atMost(Duration.ofSeconds(40)).ignoreExceptions()
                .until(() -> resources.getResourceStatus(KEY).containsKey("available"));
    }
}
