package com.example.payment.scheduler;

import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryRepository.StockCount;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationRejectedException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.infrastructure.util.ResourceReservationUnreachableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.inventory.reconciliation.enabled", havingValue = "true")
public class InventoryReconciliationJob {

    private static final int MAX_ATTEMPTS = 20;
    static final int MISMATCH_SCAN_PAGE_SIZE = 500;
    private static final Set<String> REDIS_ISSUE_TYPES = Set.of("RESERVE_RELEASE_REQUIRED",
            "ROLLBACK_RELEASE_REQUIRED", "RELEASE_REDIS_REQUIRED", "RESTORE_REDIS_REQUIRED",
            "HAND_OVER_REDIS_REQUIRED");
    private static final Set<String> REDIS_RELEASE_TYPES = Set.of(
            "RESERVE_RELEASE_REQUIRED", "ROLLBACK_RELEASE_REQUIRED", "RELEASE_REDIS_REQUIRED");
    private static final Set<String> LIVE_RESERVATION_STATUSES = Set.of("RESERVED", "CONFIRMED");

    private final InventoryRepository inventoryRepository;
    private final ResourceReservationService resourceReservationService;
    private final InventoryReservationRecordRepository inventoryReservationRecordRepository;
    private final PlatformTransactionManager transactionManager;
    private final RedisTemplate<String, Object> redisTemplate;
    private final InventorySyncIssueRepository inventorySyncIssueRepository;
    private final InventorySyncIssueService inventorySyncIssueService;
    private final com.example.payment.application.service.InventoryHoldService holds;
    private final com.example.payment.application.service.InventoryReleasePolicy releasePolicy;

    @Scheduled(fixedDelayString = "${app.inventory.reconciliation.fixed-delay-ms:60000}")
    public void reconcileInventoryCounters() {
        reconcileSyncIssues();
        cleanupExpiredReservations();
        for (InventoryMismatch mismatch : findMismatches()) {
            // Counter snapshots race live reservations. Never overwrite live Redis counters from a scan.
            log.warn("Inventory reconciliation requires review: {}", mismatch);
        }
    }

    private void cleanupExpiredReservations() {
        for (InventoryReservationRecord reservation : inventoryReservationRecordRepository
                .findByStatusAndExpiresAtBefore("RESERVED", LocalDateTime.now())) {
            try {
                if (holds.release(reservation.getReservationId(), "CANCELLED") && reservation.getSeatId() != null) {
                    releaseSeatLock(reservation);
                }
            } catch (RuntimeException failure) {
                log.warn("Reservation expiry deferred: reservationId={}", reservation.getReservationId(), failure);
            }
        }
    }

    /**
     * Redis 장애 동안 Redis 반환은 끝없이 재시도되므로 DB 복구와 몫을 나눈다. 각 몫은 마지막 시도가 오래된
     * 순으로 처리한다. 만든 순서로 고르면 계속 실패하는 행이 매번 앞자리를 차지해 뒤의 행이 차례를 얻지 못한다.
     */
    private void reconcileSyncIssues() {
        PageRequest batch = PageRequest.of(0, 50);
        retrySyncIssues(inventorySyncIssueRepository
                .findByStatusAndIssueTypeNotInOrderByUpdatedAtAsc("PENDING", REDIS_ISSUE_TYPES, batch));
        retrySyncIssues(inventorySyncIssueRepository
                .findByStatusAndIssueTypeInOrderByUpdatedAtAsc("PENDING", REDIS_ISSUE_TYPES, batch));
    }

    private void retrySyncIssues(List<InventorySyncIssue> issues) {
        for (InventorySyncIssue issue : issues) {
            if (REDIS_RELEASE_TYPES.contains(issue.getIssueType()) && hasLiveReservation(issue.getReservationId())) {
                // 재시도는 같은 예약 번호를 쓴다. 기록이 남은 뒤 재시도가 성공했으면 Redis 수량은 그 선점의 것이다.
                // 나중에 만료되거나 취소되면 그때 새 해제 기록이 남는다.
                log.info("Redis release skipped for a live reservation: issueId={}, reservationId={}",
                        issue.getIssueId(), issue.getReservationId());
                resolveIssue(issue.getIssueId());
                continue;
            }
            try {
                if ("ROLLBACK_RELEASE_REQUIRED".equals(issue.getIssueType())) {
                    // 선점이 실행되지 않았는데 남은 기록일 수 있다. Redis에 예약이 없으면 돌려줄 수량도 없으므로 끝난 것으로 본다.
                    if (!resourceReservationService.releaseUncertainResource(
                            "inventory:" + issue.getProductId(),
                            issue.getQuantity(),
                            issue.getReservationId())) {
                        log.info("Rolled back hold had no Redis reservation: issueId={}, reservationId={}",
                                issue.getIssueId(), issue.getReservationId());
                    }
                    resolveIssue(issue.getIssueId());
                } else if ("RESERVE_RELEASE_REQUIRED".equals(issue.getIssueType())
                        || "RELEASE_REDIS_REQUIRED".equals(issue.getIssueType())) {
                    resourceReservationService.releaseResource(
                            "inventory:" + issue.getProductId(),
                            issue.getQuantity(),
                            issue.getReservationId()
                    );
                    resolveIssue(issue.getIssueId());
                } else if ("HAND_OVER_REDIS_REQUIRED".equals(issue.getIssueType())) {
                    resourceReservationService.handOverResource("inventory:" + issue.getProductId(),
                            issue.getQuantity(), issue.getReplacedReservationId(), issue.getReservationId());
                    resolveIssue(issue.getIssueId());
                } else {
                    if ("RESTORE_REDIS_REQUIRED".equals(issue.getIssueType())) {
                        resourceReservationService.restoreConfirmedResource("inventory:" + issue.getProductId(),
                                issue.getQuantity(), issue.getReservationId());
                        resolveIssue(issue.getIssueId());
                    } else {
                        applyDatabaseRepair(issue);
                    }
                }
            } catch (RuntimeException failure) {
                markIssueAttemptFailed(issue.getIssueId(), failure);
                log.warn("Inventory synchronization issue retry failed: issueId={}, type={}",
                        issue.getIssueId(), issue.getIssueType(), failure);
                if (failure instanceof ResourceReservationUnreachableException) {
                    // 나머지도 제한 시간만 채우고 실패하면서 스케줄러 스레드를 붙잡으므로 다음 주기로 미룬다.
                    return;
                }
            }
        }
    }

    private boolean hasLiveReservation(String reservationId) {
        return inventoryReservationRecordRepository.findById(reservationId)
                .filter(reservation -> LIVE_RESERVATION_STATUSES.contains(reservation.getStatus()))
                .isPresent();
    }

    private void applyDatabaseRepair(InventorySyncIssue issue) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            InventorySyncIssue currentIssue = inventorySyncIssueRepository.findById(issue.getIssueId())
                    .orElseThrow(() -> new IllegalStateException("Inventory sync issue not found."));
            if (!"PENDING".equals(currentIssue.getStatus())) {
                return;
            }
            InventoryReservationRecord reservation = inventoryReservationRecordRepository
                    .findByIdForUpdate(currentIssue.getReservationId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Inventory reservation not found: " + currentIssue.getReservationId()));
            if ("RELEASE_DB_APPLY_REQUIRED".equals(currentIssue.getIssueType())) {
                // Legacy repair records must use the same fence and idempotent release as expiry/Saga.
                holds.compensate(currentIssue.getReservationId());
                currentIssue.setStatus("RESOLVED");
                currentIssue.setResolvedAt(LocalDateTime.now());
                currentIssue.setFailureReason(null);
                inventorySyncIssueRepository.save(currentIssue);
                return;
            }
            Inventory inventory = inventoryRepository.findByIdForUpdate(currentIssue.getProductId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Inventory not found: " + currentIssue.getProductId()));

            if ("CONFIRM_DB_APPLY_REQUIRED".equals(currentIssue.getIssueType())) {
                if ("RESERVED".equals(reservation.getStatus())) {
                    reservation.setStatus("CONFIRMED");
                    inventory.setReservedQuantity(Math.max(0,
                            inventory.getReservedQuantity() - currentIssue.getQuantity()));
                }
            } else {
                throw new IllegalStateException("Unsupported inventory sync issue type: " + currentIssue.getIssueType());
            }

            inventoryReservationRecordRepository.saveAndFlush(reservation);
            inventoryRepository.saveAndFlush(inventory);
            currentIssue.setStatus("RESOLVED");
            currentIssue.setResolvedAt(LocalDateTime.now());
            currentIssue.setFailureReason(null);
            inventorySyncIssueRepository.save(currentIssue);
        });
    }

    private void resolveIssue(String issueId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                inventorySyncIssueRepository.findById(issueId).ifPresent(issue -> {
                    issue.setStatus("RESOLVED");
                    issue.setResolvedAt(LocalDateTime.now());
                    issue.setFailureReason(null);
                    inventorySyncIssueRepository.save(issue);
                }));
    }

    private void markIssueAttemptFailed(String issueId, RuntimeException failure) {
        boolean counted = countsTowardGivingUp(failure);
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                inventorySyncIssueRepository.findById(issueId).ifPresent(issue -> {
                    if (counted) {
                        issue.setAttemptCount(issue.getAttemptCount() + 1);
                    }
                    issue.setStatus(counted && issue.getAttemptCount() >= MAX_ATTEMPTS ? "FAILED" : "PENDING");
                    issue.setFailureReason(describe(failure));
                    // 달라진 값이 없어도 시도한 시각을 남겨야 다음 주기에 다른 행이 먼저 처리된다.
                    issue.setUpdatedAt(LocalDateTime.now());
                    inventorySyncIssueRepository.save(issue);
                }));
    }

    /**
     * Redis 스크립트의 답을 받지 못한 실패는 세지 않는다. DB 반환은 이미 커밋됐으므로 여기서 포기하면
     * Redis 수량이 모자란 채 남는다. 스크립트가 돌려준 확정 오류와 DB 복구 실패만 센다.
     */
    private boolean countsTowardGivingUp(RuntimeException failure) {
        return failure instanceof ResourceReservationRejectedException
                || !(failure instanceof ResourceReservationInfrastructureException);
    }

    private String describe(RuntimeException failure) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
        return cause == failure ? failure.getMessage() : failure.getMessage() + ": " + cause.getMessage();
    }

    private void releaseSeatLock(InventoryReservationRecord reservation) {
        String seatLockKey = "locked_seat:" + reservation.getSeatId();
        Object currentOwner = redisTemplate.opsForValue().get(seatLockKey);
        if (currentOwner != null && currentOwner.toString().equals(reservation.getCustomerId())) {
            redisTemplate.delete(seatLockKey);
        }
    }

    /**
     * 진행 중인 예약이 있는 상품은 두 저장소의 수량이 잠시 다를 수 있어 비교하지 않는다. 상품과 예약 이력은
     * 계속 쌓이므로 한꺼번에 읽지 않고 나눠 비교한다.
     */
    public List<InventoryMismatch> findMismatches() {
        List<InventoryMismatch> mismatches = new ArrayList<>();
        String lastProductId = "";
        List<StockCount> page;
        do {
            page = inventoryRepository.findWithoutActiveReservations(
                    lastProductId, PageRequest.of(0, MISMATCH_SCAN_PAGE_SIZE));
            List<Map<String, Object>> redisStates = resourceReservationService.getResourceStatuses(
                    page.stream().map(stock -> "inventory:" + stock.getProductId()).toList());
            for (int i = 0; i < page.size(); i++) {
                InventoryMismatch mismatch = compare(page.get(i), redisStates.get(i));
                if (mismatch != null) {
                    mismatches.add(mismatch);
                }
                lastProductId = page.get(i).getProductId();
            }
        } while (page.size() == MISMATCH_SCAN_PAGE_SIZE);
        return mismatches;
    }

    private InventoryMismatch compare(StockCount stock, Map<String, Object> redisState) {
        if (redisState.isEmpty()) {
            return InventoryMismatch.missingRedisKey(stock.getProductId());
        }
        int redisAvailable = toInt(redisState.get("available"));
        int redisReserved = toInt(redisState.get("reserved"));
        if (stock.getAvailableQuantity().equals(redisAvailable)
                && stock.getReservedQuantity().equals(redisReserved)) {
            return null;
        }
        return new InventoryMismatch(
                stock.getProductId(),
                stock.getAvailableQuantity(),
                redisAvailable,
                stock.getReservedQuantity(),
                redisReserved,
                "COUNTER_MISMATCH"
        );
    }

    private int toInt(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        return Integer.parseInt(value.toString());
    }

    public record InventoryMismatch(
            String productId,
            Integer postgresAvailable,
            Integer redisAvailable,
            Integer postgresReserved,
            Integer redisReserved,
            String reason
    ) {
        static InventoryMismatch missingRedisKey(String productId) {
            return new InventoryMismatch(productId, null, null, null, null, "MISSING_REDIS_KEY");
        }
    }
}
