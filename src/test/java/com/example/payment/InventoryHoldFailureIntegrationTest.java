package com.example.payment;

import com.example.payment.application.service.AuctionService;
import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.MarketplaceCheckoutException;
import com.example.payment.domain.model.marketplace.AuctionCloseReason;
import com.example.payment.domain.model.marketplace.SaleEventStatus;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Redis와 PostgreSQL의 재고가 어긋나 선점이 실패해도, 호출자는 원래 오류를 받고 수량은 그대로여야 한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class InventoryHoldFailureIntegrationTest extends TestcontainersIntegrationSupport {

    private static final String EVENT = "EVT-AUCTION-ROLEX";
    private static final String PRODUCT = "AUCTION-ROLEX";

    @Autowired private InventoryHoldService holds;
    @Autowired private AuctionService auctions;
    @Autowired private ResourceReservationService resources;
    @Autowired private StringRedisTemplate redis;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private final String runId = UUID.randomUUID().toString().substring(0, 8);
    private Map<String, Object> eventBefore;
    private Map<String, Object> inventoryBefore;
    private Map<String, Object> redisBefore;

    @BeforeEach
    void rememberSharedFixtures() {
        eventBefore = jdbc.queryForMap("select status, ends_at, close_reason from sale_events where sale_event_id = ?", EVENT);
        inventoryBefore = jdbc.queryForMap("select total_quantity, available_quantity, reserved_quantity from inventory where product_id = ?", PRODUCT);
        redisBefore = resources.getResourceStatus("inventory:" + PRODUCT);
        jdbc.update("delete from auction_settlements where sale_event_id = ?", EVENT);
        jdbc.update("delete from auction_bids where sale_event_id = ?", EVENT);
    }

    @AfterEach
    void restoreSharedFixtures() {
        jdbc.update("delete from auction_bids where sale_event_id = ?", EVENT);
        jdbc.update("update sale_events set status = ?, ends_at = ?, close_reason = ? where sale_event_id = ?",
                eventBefore.get("status"), eventBefore.get("ends_at"), eventBefore.get("close_reason"), EVENT);
        jdbc.update("update inventory set available_quantity = ?, reserved_quantity = ? where product_id = ?",
                inventoryBefore.get("available_quantity"), inventoryBefore.get("reserved_quantity"), PRODUCT);
        resources.initializeResource("inventory:" + PRODUCT, number(redisBefore.get("total")), number(redisBefore.get("available")));
    }

    @Test
    void databaseShortageReachesTheCallerAndReturnsTheRedisStock() {
        stock(1, 0);
        String reservationId = "HOLD-FAIL-" + runId;

        assertThrows(InventoryHoldService.InsufficientInventoryException.class,
                () -> holds.hold(reservationId, PRODUCT, "CUST-" + runId, 1, LocalDateTime.now().plusMinutes(10),
                        "AUCTION_WINNER", "AUCTION_SETTLEMENT", reservationId));

        assertStock(1, 0);
        assertEquals(0, count("select count(*) from inventory_reservations where reservation_id = ?", reservationId));
        assertEquals(0, count("select count(*) from inventory_sync_issues where reservation_id = ?", reservationId));
    }

    @Test
    void redisStockThatCannotBeReturnedIsLeftForReconciliation() {
        stock(1, 0);
        String reservationId = "HOLD-LOST-" + runId;

        // 호출자가 재고 부족을 처리하고 커밋하는 경우에도 반환 실패가 기록돼야 한다.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThrows(InventoryHoldService.InsufficientInventoryException.class,
                    () -> holds.hold(reservationId, PRODUCT, "CUST-" + runId, 1, LocalDateTime.now().plusMinutes(10),
                            "AUCTION_WINNER", "AUCTION_SETTLEMENT", reservationId));
            redis.delete("inventory:reservation:" + reservationId);
        });

        assertEquals(1, count("select count(*) from inventory_sync_issues where status = 'PENDING' "
                + "and issue_type = 'ROLLBACK_RELEASE_REQUIRED' and reservation_id = ?", reservationId));
        jdbc.update("delete from inventory_sync_issues where reservation_id = ?", reservationId);
    }

    @ParameterizedTest(name = "redis={0}, database={1}")
    @CsvSource({"1, 0", "0, 0"})
    void auctionWithoutSellableStockEndsAsInventoryUnavailable(int redisStock, int databaseStock) {
        stock(redisStock, databaseStock);
        dueAuctionWithOneBid();

        var result = auctions.closeDueAuction(EVENT);

        assertEquals(AuctionCloseReason.INVENTORY_UNAVAILABLE, result.getCloseReason());
        Map<String, Object> event = jdbc.queryForMap("select status, close_reason from sale_events where sale_event_id = ?", EVENT);
        assertEquals(SaleEventStatus.ENDED.name(), event.get("status"));
        assertEquals(AuctionCloseReason.INVENTORY_UNAVAILABLE.name(), event.get("close_reason"));
        assertEquals("CANCELLED", bidStatus());
        assertEquals(0, count("select count(*) from auction_settlements where sale_event_id = ?", EVENT));
        // 트랜잭션이 커밋돼도 선점하지 못한 Redis 수량은 남지 않는다.
        assertStock(redisStock, databaseStock);
    }

    @Test
    void auctionStaysOpenUntilRedisCatchesUpWithTheDatabase() {
        stock(0, 1);
        dueAuctionWithOneBid();

        var pending = assertThrows(MarketplaceCheckoutException.class, () -> auctions.closeDueAuction(EVENT));

        assertEquals("INVENTORY_SYNC_PENDING", pending.getCode());
        assertEquals("LIVE", jdbc.queryForObject("select status from sale_events where sale_event_id = ?", String.class, EVENT));
        assertEquals("WINNING", bidStatus());
        assertStock(0, 1);

        stock(1, 1);
        assertEquals(AuctionCloseReason.SOLD, auctions.closeDueAuction(EVENT).getCloseReason());
        assertStock(0, 0);
        String winnerHold = jdbc.queryForObject(
                "select inventory_reservation_id from auction_settlements where sale_event_id = ?", String.class, EVENT);
        jdbc.update("delete from auction_settlements where sale_event_id = ?", EVENT);
        jdbc.update("delete from inventory_reservations where reservation_id = ?", winnerHold);
    }

    private void dueAuctionWithOneBid() {
        jdbc.update("update sale_events set status = 'LIVE', close_reason = null, ends_at = ? where sale_event_id = ?",
                LocalDateTime.now().minusMinutes(1), EVENT);
        jdbc.update("insert into auction_bids (bid_id, sale_event_id, customer_id, bid_amount, status, created_at) "
                + "values (?, ?, ?, 99000000, 'WINNING', now())", "BID-" + runId, EVENT, "CUST-" + runId);
    }

    private String bidStatus() {
        return jdbc.queryForObject("select status from auction_bids where bid_id = ?", String.class, "BID-" + runId);
    }

    private void stock(int redisStock, int databaseStock) {
        jdbc.update("update inventory set available_quantity = ? where product_id = ?", databaseStock, PRODUCT);
        resources.initializeResource("inventory:" + PRODUCT, 1, redisStock);
    }

    private void assertStock(int redisStock, int databaseStock) {
        assertEquals(databaseStock, count("select available_quantity from inventory where product_id = ?", PRODUCT));
        assertEquals(redisStock, number(resources.getResourceStatus("inventory:" + PRODUCT).get("available")));
    }

    private int count(String sql, Object argument) {
        return jdbc.queryForObject(sql, Integer.class, argument);
    }

    private int number(Object value) {
        return Integer.parseInt(String.valueOf(value));
    }
}
