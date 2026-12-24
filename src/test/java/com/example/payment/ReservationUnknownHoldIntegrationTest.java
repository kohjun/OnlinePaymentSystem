package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.InventoryReleasePolicy;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.application.service.ReservationOrchestrator;
import com.example.payment.application.service.ReservationService;
import com.example.payment.application.temporal.CompleteReservationActivitiesImpl;
import com.example.payment.application.temporal.CompleteReservationWorkflow;
import com.example.payment.application.temporal.CompleteReservationWorkflowImpl;
import com.example.payment.application.temporal.ReservationWorkflowCommand;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.domain.exception.ReservationException;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.infrastructure.persistence.redis.repository.CacheService;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.scheduler.InventoryReconciliationJob;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Redis가 응답하지 않아 선점 결과를 모를 때의 수량을 실제 Redis와 PostgreSQL로 확인한다.
 *
 * CLIENT PAUSE 동안 보낸 스크립트는 클라이언트에서 시간 초과로 끝나고, 멈춤이 풀리면 Redis에서 그대로 실행된다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = "spring.data.redis.timeout=500")
class ReservationUnknownHoldIntegrationTest extends TestcontainersIntegrationSupport {

    private static final int STOCK = 10;
    private static final String TASK_QUEUE = "unknown-hold";

    @Autowired private CompleteReservationActivitiesImpl activities;
    @Autowired private ResourceReservationService redis;
    @Autowired private InventoryRepository inventories;
    @Autowired private InventoryReservationRecordRepository reservations;
    @Autowired private InventorySyncIssueRepository issues;
    @Autowired private InventorySyncIssueService issueService;
    @Autowired private InventoryHoldService holds;
    @Autowired private InventoryReleasePolicy releasePolicy;
    @Autowired private ReservationOrchestrator orchestrator;
    @Autowired private CacheService cacheService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RedisTemplate<String, Object> redisTemplate;
    @Autowired private JdbcTemplate jdbc;

    private final String productId = "UNKNOWN-HOLD-" + UUID.randomUUID();
    private final String key = "inventory:" + productId;

    @BeforeEach
    void setUp() {
        jdbc.update("insert into products (id, name, description, price, category, created_at, updated_at) "
                + "values (?, 'Unknown hold', 'Unknown hold', 100.00, 'TEST', now(), now())", productId);
        redis.initializeResource(key, STOCK, STOCK);
    }

    @AfterEach
    void resumeRedis() throws Exception {
        redisCli("CLIENT", "UNPAUSE");
    }

    @Test
    void lateReserveScriptIsReturnedAfterEveryAttemptTimedOut() throws Exception {
        saveInventory();
        cacheOnlyTheReserveScript();
        redisCli("CLIENT", "PAUSE", "60000", "WRITE");

        String workflowId = "unknown-hold-" + UUID.randomUUID();
        assertEquals("FAILED", runWorkflow(workflowId));

        InventorySyncIssue issue = onlyIssue();
        assertEquals("ROLLBACK_RELEASE_REQUIRED", issue.getIssueType());
        assertEquals("PENDING", issue.getStatus());
        assertTrue(reservations.findById(issue.getReservationId()).isEmpty());

        redisCli("CLIENT", "UNPAUSE");
        assertRedis(STOCK - 1, 1);

        reconcile();

        assertRedis(STOCK, 0);
        assertEquals("RESOLVED", onlyIssue().getStatus());
        assertDatabase(STOCK, 0);
    }

    @Test
    void compensationReturnsTheHoldThatTheDatabaseNeverRecorded() throws Exception {
        saveInventory();
        ReservationWorkflowCommand command = command();
        redis.reserveResource(key + ":warm-up", 1, Duration.ofMinutes(5), "WARM-UP-" + UUID.randomUUID());
        redisCli("CLIENT", "PAUSE", "60000", "WRITE");
        assertThrows(ResourceReservationInfrastructureException.class, () -> activities.reserveInventory(command));
        redisCli("CLIENT", "UNPAUSE");
        assertRedis(STOCK - 1, 1);

        activities.cancelReservation(command, "every attempt failed");
        activities.cancelReservation(command, "duplicate activity");

        assertRedis(STOCK, 0);
        assertTrue(issuesForProduct().isEmpty());
    }

    @Test
    void reserveScriptArrivingAfterCompensationTakesNoStock() {
        ReservationWorkflowCommand command = command();

        activities.cancelReservation(command, "every attempt failed");

        assertThrows(ResourceReservationInfrastructureException.class, () ->
                redis.reserveResource(key, 1, Duration.ofMinutes(5), command.getReservationId()));
        assertRedis(STOCK, 0);
    }

    @Test
    void retryAfterDatabaseFailureReusesItsRedisHold() {
        ReservationWorkflowCommand command = command();
        // DB 재고 행이 없어 첫 시도는 Redis 선점 뒤에 실패한다.
        assertThrows(IllegalStateException.class, () -> activities.reserveInventory(command));
        assertRedis(STOCK - 1, 1);

        saveInventory();
        assertTrue(activities.reserveInventory(command).isSuccess());

        assertRedis(STOCK - 1, 1);
        assertDatabase(STOCK - 1, 1);
        assertTrue(issuesForProduct().isEmpty());
    }

    @Test
    void releaseRecordLeftByAFailedAttemptDoesNotCancelTheLiveHold() {
        saveInventory();
        ReservationWorkflowCommand command = command();
        // 이전 버전의 액티비티는 실패한 시도마다 해제 기록을 남겼고, 그 뒤 재시도가 성공할 수 있었다.
        issueService.record(command.getReservationId(), productId, 1, "RESERVE_RELEASE_REQUIRED",
                new ResourceReservationInfrastructureException("Redis release timed out"));
        assertTrue(activities.reserveInventory(command).isSuccess());

        reconcile();

        assertEquals("RESOLVED", onlyIssue().getStatus());
        assertRedis(STOCK - 1, 1);
        assertDatabase(STOCK - 1, 1);
        assertTrue(activities.confirmInventory(command).isSuccess());
        assertRedis(STOCK - 1, 0);
        assertDatabase(STOCK - 1, 0);
    }

    @Test
    void standaloneReservationThatTimedOutIsReturnedByReconciliation() throws Exception {
        cacheOnlyTheReserveScript();
        redisCli("CLIENT", "PAUSE", "60000", "WRITE");

        assertEquals("SYSTEM_ERROR",
                orchestrator.createInventoryReservationOnly(productId, "CUS-UNKNOWN-HOLD", 1, "test").getErrorCode());

        InventorySyncIssue issue = onlyIssue();
        assertEquals("ROLLBACK_RELEASE_REQUIRED", issue.getIssueType());
        assertTrue(reservations.findById(issue.getReservationId()).isEmpty());

        redisCli("CLIENT", "UNPAUSE");
        assertRedis(STOCK - 1, 1);

        reconcile();

        assertRedis(STOCK, 0);
        assertEquals("RESOLVED", onlyIssue().getStatus());
    }

    @Test
    void standaloneReservationReturnsItsHoldAtOnceWhenOnlyTheResponseWasLost() {
        ResourceReservationService responseLost = spy(redis);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            assertRedis(STOCK - 1, 1);
            throw new ResourceReservationInfrastructureException("response lost");
        }).when(responseLost).reserveResource(anyString(), anyInt(), any(), anyString());

        assertThrows(ReservationException.class, () -> reserveStandalone(
                new ReservationService(cacheService, responseLost, reservations, issueService, holds)));

        assertRedis(STOCK, 0);
        assertTrue(issuesForProduct().isEmpty());
    }

    @Test
    void standaloneReservationThatTheDatabaseRejectedIsReturnedAfterRedisRecovers() throws Exception {
        cacheOnlyTheReserveScript();
        InventoryHoldService failing = mock(InventoryHoldService.class);
        when(failing.recordStandaloneHold(anyString(), anyString(), anyString(), anyInt(), any())).thenAnswer(invocation -> {
            redisCli("CLIENT", "PAUSE", "60000", "WRITE");
            throw new DataAccessResourceFailureException("connection lost");
        });

        assertThrows(ReservationException.class, () -> reserveStandalone(
                new ReservationService(cacheService, redis, reservations, issueService, failing)));

        assertEquals("ROLLBACK_RELEASE_REQUIRED", onlyIssue().getIssueType());
        redisCli("CLIENT", "UNPAUSE");
        assertRedis(STOCK - 1, 1);

        reconcile();

        assertRedis(STOCK, 0);
        assertEquals("RESOLVED", onlyIssue().getStatus());
    }

    private void reserveStandalone(ReservationService service) {
        service.reserveInventory("TX-UNKNOWN-HOLD", productId, "CUS-UNKNOWN-HOLD", 1, "test");
    }

    /** 멈춘 동안 보낸 선점은 풀린 뒤 실행되고, 해제는 스크립트가 없어 실행되지 않게 한다. 되돌리는 일은 대사 작업에 남는다. */
    private void cacheOnlyTheReserveScript() throws Exception {
        redisCli("SCRIPT", "FLUSH");
        redis.reserveResource(key + ":warm-up", 1, Duration.ofMinutes(5), "WARM-UP-" + UUID.randomUUID());
    }

    private String runWorkflow(String workflowId) {
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            Worker worker = environment.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
            environment.start();
            return environment.getWorkflowClient().newWorkflowStub(CompleteReservationWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build())
                    .process(request()).getStatus();
        }
    }

    private void reconcile() {
        // 한 번에 처리하는 수가 정해져 있으므로 다른 테스트가 남긴 기록보다 먼저 처리되게 한다.
        jdbc.update("update inventory_sync_issues set updated_at = updated_at - interval '1 year' where product_id = ?",
                productId);
        // 만료 정리까지 돌리면 다른 테스트의 예약을 건드리므로 동기화 기록 처리만 실행한다.
        ReflectionTestUtils.invokeMethod(new InventoryReconciliationJob(inventories, redis, reservations,
                transactionManager, redisTemplate, issues, issueService, holds, releasePolicy), "reconcileSyncIssues");
    }

    private ReservationWorkflowCommand command() {
        String suffix = UUID.randomUUID().toString();
        return ReservationWorkflowCommand.from("WF-" + suffix, "RES-" + suffix, "ORD-" + suffix, "PAY-" + suffix, request());
    }

    private CompleteReservationRequest request() {
        return CompleteReservationRequest.builder()
                .idempotencyKey("unknown-hold").correlationId("COR-unknown-hold")
                .productId(productId).customerId("CUS-UNKNOWN-HOLD").quantity(1).clientId("test")
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(new BigDecimal("100.00")).currency("KRW").paymentMethod("CREDIT_CARD").build())
                .build();
    }

    private void saveInventory() {
        inventories.saveAndFlush(Inventory.builder().productId(productId)
                .totalQuantity(STOCK).availableQuantity(STOCK).reservedQuantity(0).build());
    }

    private InventorySyncIssue onlyIssue() {
        List<InventorySyncIssue> found = issuesForProduct();
        assertEquals(1, found.size());
        return found.get(0);
    }

    private List<InventorySyncIssue> issuesForProduct() {
        return issues.findAll().stream().filter(issue -> productId.equals(issue.getProductId())).toList();
    }

    private void assertRedis(int available, int reserved) {
        Map<String, Object> status = redis.getResourceStatus(key);
        assertEquals(available, Integer.parseInt(String.valueOf(status.get("available"))), "redis available");
        assertEquals(reserved, Integer.parseInt(String.valueOf(status.get("reserved"))), "redis reserved");
    }

    private void assertDatabase(int available, int reserved) {
        Inventory inventory = inventories.findById(productId).orElseThrow();
        assertEquals(available, inventory.getAvailableQuantity(), "database available");
        assertEquals(reserved, inventory.getReservedQuantity(), "database reserved");
    }

    private static void redisCli(String... arguments) throws Exception {
        var result = REDIS.execInContainer(java.util.stream.Stream.concat(
                java.util.stream.Stream.of("redis-cli"), java.util.Arrays.stream(arguments)).toArray(String[]::new));
        assertEquals("OK", result.getStdout().trim(), result.getStderr());
    }
}
