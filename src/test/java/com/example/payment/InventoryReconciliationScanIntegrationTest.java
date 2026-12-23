package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.scheduler.InventoryReconciliationJob;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 재고 점검의 비용이 상품과 예약 이력이 쌓여도 상품 수에 비례해 늘지 않는지 확인한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class InventoryReconciliationScanIntegrationTest extends TestcontainersIntegrationSupport {

    private static final int PRODUCTS = 1_100;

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
    @Autowired private EntityManagerFactory entityManagerFactory;

    private final String prefix = "SCAN-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    private InventoryReconciliationJob job;

    @BeforeEach
    void stockProductsWithLongHistory() {
        job = new InventoryReconciliationJob(inventories, resources, reservations, transactionManager,
                redisTemplate, issues, issueService, holds, releasePolicy);
        jdbc.update("insert into products (id, name, price, category, created_at, updated_at) "
                + "select ? || n, 'scan test', 1000, 'TEST', now(), now() from generate_series(1, ?) n", prefix, PRODUCTS);
        jdbc.update("insert into inventory (product_id, total_quantity, available_quantity, reserved_quantity, version, last_updated_at) "
                + "select ? || n, 5, 5, 0, 0, now() from generate_series(1, ?) n", prefix, PRODUCTS);
        for (int product = 1; product <= 3; product++) {
            history(product, "CONFIRMED", 200);
        }
        for (int product = 1; product <= PRODUCTS; product++) {
            resources.initializeResource("inventory:" + prefix + product, 5, 5);
        }
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from inventory_reservations where product_id like ?", prefix + "%");
        jdbc.update("delete from inventory where product_id like ?", prefix + "%");
        jdbc.update("delete from products where id like ?", prefix + "%");
        redisTemplate.delete(java.util.stream.IntStream.rangeClosed(1, PRODUCTS)
                .mapToObj(product -> "inventory:" + prefix + product).toList());
    }

    @Test
    void scanFindsMismatchesWithoutLoadingReservationHistory() {
        resources.initializeResource("inventory:" + prefix + "1", 5, 4);
        redisTemplate.delete("inventory:" + prefix + "2");
        // 진행 중인 예약이 있는 상품은 수량이 달라도 비교하지 않는다.
        resources.initializeResource("inventory:" + prefix + "3", 5, 4);
        history(3, "RESERVED", 1);
        resources.initializeResource("inventory:" + prefix + PRODUCTS, 5, 2);

        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        List<InventoryReconciliationJob.InventoryMismatch> mismatches;
        long statements;
        long loadedReservations;
        try {
            mismatches = job.findMismatches();
            statements = statistics.getPrepareStatementCount();
            loadedReservations = statistics.getEntityStatistics(
                    com.example.payment.domain.entity.InventoryReservationRecord.class.getName()).getLoadCount();
        } finally {
            statistics.setStatisticsEnabled(false);
        }

        Map<String, String> found = mismatches.stream()
                .filter(mismatch -> mismatch.productId().startsWith(prefix))
                .collect(Collectors.toMap(InventoryReconciliationJob.InventoryMismatch::productId,
                        InventoryReconciliationJob.InventoryMismatch::reason));
        assertEquals(Map.of(prefix + "1", "COUNTER_MISMATCH", prefix + "2", "MISSING_REDIS_KEY",
                prefix + PRODUCTS, "COUNTER_MISMATCH"), found);
        assertEquals(0, loadedReservations);
        // 500개씩 읽어 세 번이면 되지만, 통계에는 같은 서버에서 도는 다른 예약 작업의 쿼리도 잡힌다.
        assertTrue(statements < 50, "The scan must not query per product: statements=" + statements);
    }

    private void history(int product, String status, int count) {
        jdbc.update("insert into inventory_reservations (reservation_id, product_id, customer_id, quantity, status, "
                        + "authorization_state, origin, created_at, updated_at, expires_at) "
                        + "select ? || n, ?, 'CUST-SCAN', 1, ?, 'UNTRACKED', 'CHECKOUT', now(), now(), now() + interval '1 hour' "
                        + "from generate_series(1, ?) n",
                "RSV-" + prefix + product + "-" + status + "-", prefix + product, status, count);
    }
}
