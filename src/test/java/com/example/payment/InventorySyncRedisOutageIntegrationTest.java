package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.scheduler.InventoryReconciliationJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Redis 장애가 길어도 DB에 커밋된 재고 반환이 Redis까지 닿는지 확인한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class InventorySyncRedisOutageIntegrationTest extends TestcontainersIntegrationSupport {

    private static final int LAST_ATTEMPT = 19;
    private static final int BATCH_SIZE = 50;

    @Autowired private InventoryHoldService holds;
    @Autowired private InventoryRepository inventories;
    @Autowired private InventoryReservationRecordRepository reservations;
    @Autowired private InventorySyncIssueRepository issues;
    @Autowired private InventorySyncIssueService issueService;
    @Autowired private InventoryReleasePolicy releasePolicy;
    @Autowired private ResourceReservationService resources;
    @Autowired private RedisTemplate<String, Object> redisTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private final String runId = UUID.randomUUID().toString().substring(0, 8);
    private final String productId = "SYNC-" + runId;
    // 다른 테스트가 남긴 작업보다 먼저 처리되게 한다.
    private final LocalDateTime longAgo = LocalDateTime.of(2000, 1, 1, 0, 0);
    private InventoryReconciliationJob job;

    @BeforeEach
    void stockFive() {
        job = new InventoryReconciliationJob(inventories, resources, reservations, transactionManager,
                redisTemplate, issues, issueService, holds, releasePolicy);
        jdbc.update("insert into products (id, name, price, category, created_at, updated_at) "
                + "values (?, 'sync test', 1000, 'TEST', now(), now())", productId);
        inventories.save(Inventory.builder().productId(productId).totalQuantity(5).availableQuantity(5)
                .reservedQuantity(0).lastUpdatedAt(LocalDateTime.now()).build());
        resources.initializeResource("inventory:" + productId, 5, 5);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from inventory_sync_issues where product_id = ?", productId);
        jdbc.update("delete from inventory_reservations where product_id = ?", productId);
        jdbc.update("delete from inventory where product_id = ?", productId);
        jdbc.update("delete from products where id = ?", productId);
    }

    @Test
    void committedReturnsReachRedisAfterALongOutage() {
        String expired = "HOLD-" + runId;
        holds.hold(expired, productId, "CUST-" + runId, 1, LocalDateTime.now().plusMinutes(10),
                "CHECKOUT", "TEST", expired);
        // 주문이 끝나 Redis에서도 확정된 뒤 취소된 수량이다.
        resources.reserveResource("inventory:" + productId, 1, null, "SOLD-" + runId);
        resources.confirmResource("inventory:" + productId, 1, "SOLD-" + runId);
        assertRedis(3, 1);

        var docker = REDIS.getDockerClient();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertTrue(holds.release(expired, "EXPIRED"));
            assertEquals(5, inventories.findById(productId).orElseThrow().getAvailableQuantity());
            jdbc.update("update inventory_sync_issues set attempt_count = ?, updated_at = ? where reservation_id = ?",
                    LAST_ATTEMPT, longAgo, expired);
            saveIssue("RESTORE_REDIS_REQUIRED", "CANCEL-" + runId, LAST_ATTEMPT, longAgo.plusDays(1));

            runPass();
            runPass();

            assertEquals(2, count("PENDING"));
            assertEquals(0, count("FAILED"));
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        // 실패한 시도로 차례가 맨 뒤로 갔다. 다른 테스트가 남긴 기록이 한 번에 처리하는 수보다 많아도 먼저 처리되게 한다.
        jdbc.update("update inventory_sync_issues set updated_at = ? where product_id = ?", longAgo, productId);
        runPass();

        assertEquals(2, count("RESOLVED"));
        assertRedis(5, 0);
    }

    @Test
    void rowsThatKeepFailingDoNotHoldBackOtherRepairs() {
        for (int i = 0; i < BATCH_SIZE; i++) {
            saveIssue("RELEASE_REDIS_REQUIRED", "MISSING-" + runId + "-" + i, 0, longAgo);
        }
        resources.reserveResource("inventory:" + productId, 1, null, "HOLD-" + runId);
        saveIssue("RELEASE_REDIS_REQUIRED", "HOLD-" + runId, 0, longAgo.plusDays(1));
        String confirmed = "CONFIRM-" + runId;
        holds.hold(confirmed, productId, "CUST-" + runId, 1, LocalDateTime.now().plusMinutes(10),
                "CHECKOUT", "TEST", confirmed);
        saveIssue("CONFIRM_DB_APPLY_REQUIRED", confirmed, 0, longAgo.plusDays(1));

        runPass();
        assertEquals("CONFIRMED", reservations.findById(confirmed).orElseThrow().getStatus());

        runPass();
        assertEquals("RESOLVED", jdbc.queryForObject(
                "select status from inventory_sync_issues where reservation_id = ?", String.class, "HOLD-" + runId));
        assertEquals(BATCH_SIZE, count("PENDING"));
    }

    private void runPass() {
        ReflectionTestUtils.invokeMethod(job, "reconcileSyncIssues");
    }

    private void saveIssue(String type, String reservationId, int attempts, LocalDateTime lastTriedAt) {
        String issueId = "TEST-" + UUID.randomUUID();
        issues.saveAndFlush(InventorySyncIssue.builder().issueId(issueId).reservationId(reservationId)
                .productId(productId).quantity(1).issueType(type).status("PENDING").attemptCount(attempts)
                .createdAt(lastTriedAt).build());
        jdbc.update("update inventory_sync_issues set updated_at = ? where issue_id = ?", lastTriedAt, issueId);
    }

    private int count(String status) {
        return jdbc.queryForObject("select count(*) from inventory_sync_issues where product_id = ? and status = ?",
                Integer.class, productId, status);
    }

    private void assertRedis(int available, int reserved) {
        var state = resources.getResourceStatus("inventory:" + productId);
        assertEquals(available, Integer.parseInt(String.valueOf(state.get("available"))));
        assertEquals(reserved, Integer.parseInt(String.valueOf(state.get("reserved"))));
    }
}
