package com.example.payment;

import com.example.payment.application.service.AuctionService;
import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.RaffleService;
import com.example.payment.application.temporal.CompleteReservationActivitiesImpl;
import com.example.payment.application.temporal.ReservationWorkflowCommand;
import com.example.payment.domain.entity.InventorySyncIssue;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.model.marketplace.AuctionCloseReason;
import com.example.payment.domain.model.marketplace.AuctionSettlement;
import com.example.payment.domain.model.marketplace.AuctionSettlementStatus;
import com.example.payment.domain.model.marketplace.ListingStatus;
import com.example.payment.domain.model.marketplace.RaffleCheckoutStatus;
import com.example.payment.domain.model.marketplace.RaffleEntryStatus;
import com.example.payment.domain.model.marketplace.RaffleWinner;
import com.example.payment.domain.model.marketplace.SaleEvent;
import com.example.payment.domain.model.marketplace.SaleEventStatus;
import com.example.payment.domain.repository.AuctionBidRepository;
import com.example.payment.domain.repository.AuctionSettlementRepository;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.domain.repository.MarketplaceListingRepository;
import com.example.payment.domain.repository.RaffleEntryRepository;
import com.example.payment.domain.repository.RaffleWinnerRepository;
import com.example.payment.domain.repository.SaleEventRepository;
import com.example.payment.infrastructure.security.CommerceActor;
import com.example.payment.infrastructure.util.ResourceReservationRejectedException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.AuctionBidRequest;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.request.RaffleDrawRequest;
import com.example.payment.presentation.dto.request.RaffleEntryRequest;
import com.example.payment.scheduler.InventoryReconciliationJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 낙찰·당첨자가 기한 안에 결제하지 않았을 때 다음 순위에게 재고를 넘기는 흐름.
 * 재고가 하나뿐이면 만료된 예약이 쥔 수량 말고는 넘길 재고가 없다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class WinnerOfferSuccessionIntegrationTest extends TestcontainersIntegrationSupport {

    private static final String AUCTION_ID = "EVT-AUCTION-ROLEX";
    private static final String AUCTION_PRODUCT = "AUCTION-ROLEX";
    private static final String RAFFLE_ID = "EVT-DRAW-NIKE";
    private static final String RAFFLE_PRODUCT = "DRAW-NIKE";

    @Autowired private AuctionService auctionService;
    @Autowired private RaffleService raffleService;
    @Autowired private InventoryHoldService inventoryHoldService;
    @Autowired private CompleteReservationActivitiesImpl activities;
    @Autowired private ResourceReservationService resourceReservationService;
    @Autowired private SaleEventRepository saleEventRepository;
    @Autowired private MarketplaceListingRepository listingRepository;
    @Autowired private AuctionBidRepository auctionBidRepository;
    @Autowired private AuctionSettlementRepository settlementRepository;
    @Autowired private RaffleEntryRepository raffleEntryRepository;
    @Autowired private RaffleWinnerRepository raffleWinnerRepository;
    @Autowired private InventoryRepository inventoryRepository;
    @Autowired private InventoryReservationRecordRepository reservationRepository;
    @Autowired private InventorySyncIssueRepository syncIssueRepository;
    // 예약 키는 Lua 스크립트가 문자열로 쓰므로 JSON 템플릿으로는 읽을 수 없다.
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private AutowireCapableBeanFactory beanFactory;

    @BeforeEach
    void singleUnitEvents() {
        clearEvents();
        stock(AUCTION_PRODUCT, 1, 1, 1);
        stock(RAFFLE_PRODUCT, 1, 1, 1);
    }

    @AfterEach
    void restoreSeedState() {
        clearEvents();
        stock(AUCTION_PRODUCT, 1, 1, 1);
        stock(RAFFLE_PRODUCT, 10, 10, 10);
    }

    @Test
    void expiredAuctionOfferMovesToNextBidderWithTheOnlyUnit() {
        AuctionSettlement first = closeAuctionWithTwoBidders();

        assertTrue(expire(first));

        List<AuctionSettlement> offers = offers();
        assertEquals(List.of(AuctionSettlementStatus.EXPIRED, AuctionSettlementStatus.AWAITING_PAYMENT),
                offers.stream().map(AuctionSettlement::getStatus).toList());
        AuctionSettlement next = offers.get(1);
        assertEquals("BIDDER-SECOND", next.getCustomerId());
        assertHandedOver(AUCTION_PRODUCT, first.getInventoryReservationId(), next.getInventoryReservationId());
        assertCanBeConfirmed(AUCTION_PRODUCT, next.getInventoryReservationId());
    }

    @Test
    void expiredRaffleOfferMovesToNextEntrantWithTheOnlyUnit() {
        RaffleWinner first = drawRaffleWithTwoEntrants();

        assertTrue(expire(first));

        RaffleWinner expired = raffleWinnerRepository.findById(first.getWinnerId()).orElseThrow();
        assertEquals(RaffleCheckoutStatus.EXPIRED, expired.getCheckoutStatus());
        RaffleWinner next = raffleWinnerRepository
                .findFirstBySaleEventIdOrderByOfferSequenceDesc(RAFFLE_ID).orElseThrow();
        assertEquals(RaffleCheckoutStatus.PENDING, next.getCheckoutStatus());
        assertEquals(2, next.getOfferSequence());
        assertNotEquals(first.getCustomerId(), next.getCustomerId());
        assertEquals(RaffleEntryStatus.WINNER,
                raffleEntryRepository.findById(next.getEntryId()).orElseThrow().getStatus());
        assertHandedOver(RAFFLE_PRODUCT, first.getInventoryReservationId(), next.getInventoryReservationId());
        assertCanBeConfirmed(RAFFLE_PRODUCT, next.getInventoryReservationId());
    }

    @Test
    void rolledBackSuccessionLeavesRedisUntouched() {
        AuctionSettlement first = closeAuctionWithTwoBidders();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertTrue(expire(first));
            status.setRollbackOnly();
        });

        assertEquals(1, offers().size());
        assertEquals(AuctionSettlementStatus.AWAITING_PAYMENT, offers().get(0).getStatus());
        assertStock(AUCTION_PRODUCT, 0, 1);
        assertEquals("RESERVED", redisStatus(first.getInventoryReservationId()));

        assertTrue(expire(first));
        assertHandedOver(AUCTION_PRODUCT, first.getInventoryReservationId(),
                offers().get(1).getInventoryReservationId());
    }

    @Test
    void twoInstancesExpiringTheSameAuctionOfferHandItOverOnce() throws Exception {
        AuctionSettlement first = closeAuctionWithTwoBidders();

        assertEquals(1, expireOnTwoInstances(AUCTION_ID, () -> expire(first)));

        assertEquals(List.of(AuctionSettlementStatus.EXPIRED, AuctionSettlementStatus.AWAITING_PAYMENT),
                offers().stream().map(AuctionSettlement::getStatus).toList());
        assertEquals(AuctionCloseReason.SOLD,
                saleEventRepository.findById(AUCTION_ID).orElseThrow().getCloseReason());
        assertStock(AUCTION_PRODUCT, 0, 1);
    }

    @Test
    void twoInstancesExpiringTheSameRaffleOfferHandItOverOnce() throws Exception {
        // 재고가 남아 있으면 두 번째 처리가 품절로 멈추지 않고 한 명에게 더 넘길 수 있다.
        stock(RAFFLE_PRODUCT, 2, 2, 2);
        RaffleWinner first = drawRaffle(List.of("ENTRANT-1", "ENTRANT-2", "ENTRANT-3"));

        assertEquals(1, expireOnTwoInstances(RAFFLE_ID, () -> expire(first)));

        assertEquals(2, raffleWinnerRepository.countBySaleEventId(RAFFLE_ID));
        assertEquals(1, raffleEntryRepository.countBySaleEventIdAndStatus(RAFFLE_ID, RaffleEntryStatus.WAITLISTED));
        assertStock(RAFFLE_PRODUCT, 1, 1);
    }

    @Test
    void reconciliationAppliesHandOverThatRedisMissed() {
        AuctionSettlement first = closeAuctionWithTwoBidders();
        assertTrue(expire(first));
        String expired = first.getInventoryReservationId();
        String next = offers().get(1).getInventoryReservationId();
        undoRedisHandOver(expired, next);

        reconcileSyncIssues();

        assertHandedOver(AUCTION_PRODUCT, expired, next);
        assertSyncIssues("RESOLVED", 1);
    }

    @Test
    void offerThatOnlyRedisConfirmedStillMovesToTheNextBidder() {
        AuctionSettlement first = closeAuctionWithTwoBidders();
        String expired = first.getInventoryReservationId();
        // 확정 스크립트는 실행됐지만 응답이나 DB 커밋을 잃고 결제가 환불된 상태다.
        assertTrue(resourceReservationService.confirmResource("inventory:" + AUCTION_PRODUCT, 1, expired));
        assertEquals("CONFIRMED", redisStatus(expired));

        assertTrue(expire(first));

        String next = offers().get(1).getInventoryReservationId();
        assertHandedOver(AUCTION_PRODUCT, expired, next);
        reconcileSyncIssues();
        assertHandedOver(AUCTION_PRODUCT, expired, next);
        assertSyncIssues("RESOLVED", 1);

        assertCanBeConfirmed(AUCTION_PRODUCT, next);
        assertTrue(resourceReservationService.handOverResource("inventory:" + AUCTION_PRODUCT, 1, expired, next));
        assertEquals("CONFIRMED", redisStatus(next));
        assertStock(AUCTION_PRODUCT, 0, 0);
    }

    @Test
    void successorPayingBeforeReconciliationKeepsTheUnit() {
        bid("BIDDER-THIRD", "8600000.00");
        bid("BIDDER-SECOND", "8700000.00");
        bid("BIDDER-FIRST", "8800000.00");
        auctionService.closeDueAuction(AUCTION_ID);
        AuctionSettlement first = offers().get(0);
        assertTrue(expire(first));
        AuctionSettlement second = offers().get(1);
        assertTrue(expire(second));
        AuctionSettlement third = offers().get(2);
        assertEquals("BIDDER-THIRD", third.getCustomerId());
        // 두 번 모두 커밋 직후 Redis 반영에 실패해, Redis에는 첫 낙찰자의 예약만 있다.
        undoRedisHandOver(second.getInventoryReservationId(), third.getInventoryReservationId());
        undoRedisHandOver(first.getInventoryReservationId(), second.getInventoryReservationId());
        ReservationWorkflowCommand payment = paymentOf(third);

        // 옮길 수 없으면 확정하지 않고 실패하며, 다음 시도가 이어서 처리한다.
        redisTemplate.opsForHash().put("inventory:reservation:" + first.getInventoryReservationId(),
                "status", "CANCELLED");
        assertThrows(ResourceReservationRejectedException.class, () -> activities.confirmInventory(payment));
        assertEquals("RESERVED",
                reservationRepository.findById(third.getInventoryReservationId()).orElseThrow().getStatus());
        assertStock(AUCTION_PRODUCT, 0, 1);
        redisTemplate.opsForHash().put("inventory:reservation:" + first.getInventoryReservationId(),
                "status", "RESERVED");

        assertTrue(activities.confirmInventory(payment).isSuccess());

        assertPaidAfterTwoHandOvers(first, second, third);
        assertSyncIssues("PENDING", 2);

        // 뒤늦게 돈 재조정 작업은 기록만 닫는다.
        reconcileSyncIssues();

        assertPaidAfterTwoHandOvers(first, second, third);
        assertSyncIssues("RESOLVED", 2);
    }

    @Test
    void expiredWinnerCannotConfirmTheUnitThatMovedToTheNextBidder() {
        AuctionSettlement first = closeAuctionWithTwoBidders();
        assertTrue(expire(first));
        AuctionSettlement next = offers().get(1);
        String expired = first.getInventoryReservationId();
        // 확정을 기다리던 결제가 외부에서 취소돼 재고가 넘어갔지만, Redis에는 아직 앞 순위의 예약만 있다.
        undoRedisHandOver(expired, next.getInventoryReservationId());

        assertFalse(activities.confirmInventory(paymentOf(first)).isSuccess());

        assertEquals("RESERVED", redisStatus(expired));
        assertStock(AUCTION_PRODUCT, 0, 1);

        assertTrue(activities.confirmInventory(paymentOf(next)).isSuccess());

        assertEquals("EXPIRED", reservationRepository.findById(expired).orElseThrow().getStatus());
        assertEquals("CANCELLED", redisStatus(expired));
        assertEquals("CONFIRMED", redisStatus(next.getInventoryReservationId()));
        assertStock(AUCTION_PRODUCT, 0, 0);
    }

    @Test
    void auctionSuccessionStillWorksAfterCleanupReleasedTheExpiredHold() {
        AuctionSettlement first = closeAuctionWithTwoBidders();
        releaseLikeCleanupJob(first.getInventoryReservationId());

        assertTrue(expire(first));

        AuctionSettlement next = offers().get(1);
        assertEquals(AuctionSettlementStatus.AWAITING_PAYMENT, next.getStatus());
        assertStock(AUCTION_PRODUCT, 0, 1);
        assertEquals("RESERVED", redisStatus(next.getInventoryReservationId()));
    }

    @Test
    void auctionOfferExpiresWithoutSuccessorWhenStockIsReallyGone() {
        AuctionSettlement first = closeAuctionWithTwoBidders();
        releaseLikeCleanupJob(first.getInventoryReservationId());
        stock(AUCTION_PRODUCT, 1, 0, 0);

        assertTrue(expire(first));

        assertEquals(List.of(AuctionSettlementStatus.EXPIRED),
                offers().stream().map(AuctionSettlement::getStatus).toList());
        assertEquals(AuctionCloseReason.INVENTORY_UNAVAILABLE,
                saleEventRepository.findById(AUCTION_ID).orElseThrow().getCloseReason());
        assertStock(AUCTION_PRODUCT, 0, 0);
        assertFalse(expire(first));
    }

    @Test
    void raffleOfferExpiresWithoutSuccessorWhenStockIsReallyGone() {
        RaffleWinner first = drawRaffleWithTwoEntrants();
        releaseLikeCleanupJob(first.getInventoryReservationId());
        stock(RAFFLE_PRODUCT, 1, 0, 0);

        assertTrue(expire(first));

        assertEquals(RaffleCheckoutStatus.EXPIRED,
                raffleWinnerRepository.findById(first.getWinnerId()).orElseThrow().getCheckoutStatus());
        assertEquals(1, raffleWinnerRepository.countBySaleEventId(RAFFLE_ID));
        // 결제 기회를 받지 못한 응모자를 당첨으로 표시하지 않는다.
        assertEquals(1, raffleEntryRepository.countBySaleEventIdAndStatus(RAFFLE_ID, RaffleEntryStatus.WAITLISTED));
        assertStock(RAFFLE_PRODUCT, 0, 0);
    }

    @Test
    void successionWaitsWhileOnlyRedisLacksTheReleasedUnit() {
        AuctionSettlement first = closeAuctionWithTwoBidders();
        releaseLikeCleanupJob(first.getInventoryReservationId());
        stock(AUCTION_PRODUCT, 1, 1, 0);

        assertThrows(RuntimeException.class, () -> expire(first));
        assertEquals(List.of(AuctionSettlementStatus.AWAITING_PAYMENT),
                offers().stream().map(AuctionSettlement::getStatus).toList());

        stock(AUCTION_PRODUCT, 1, 1, 1);
        assertTrue(expire(first));
        assertEquals(AuctionSettlementStatus.AWAITING_PAYMENT, offers().get(1).getStatus());
        assertStock(AUCTION_PRODUCT, 0, 1);
    }

    private AuctionSettlement closeAuctionWithTwoBidders() {
        bid("BIDDER-SECOND", "8600000.00");
        bid("BIDDER-FIRST", "8800000.00");
        auctionService.closeDueAuction(AUCTION_ID);
        AuctionSettlement first = offers().get(0);
        assertEquals("BIDDER-FIRST", first.getCustomerId());
        assertStock(AUCTION_PRODUCT, 0, 1);
        return first;
    }

    private void bid(String customerId, String amount) {
        AuctionBidRequest request = new AuctionBidRequest();
        request.setBidAmount(new BigDecimal(amount));
        auctionService.placeBid(AUCTION_ID, new CommerceActor("USER-" + customerId, customerId), request);
    }

    private RaffleWinner drawRaffleWithTwoEntrants() {
        RaffleWinner first = drawRaffle(List.of("ENTRANT-1", "ENTRANT-2"));
        assertStock(RAFFLE_PRODUCT, 0, 1);
        return first;
    }

    private RaffleWinner drawRaffle(List<String> customerIds) {
        for (String customerId : customerIds) {
            raffleService.enter(RAFFLE_ID, new CommerceActor("USER-" + customerId, customerId),
                    new RaffleEntryRequest());
        }
        RaffleDrawRequest draw = new RaffleDrawRequest();
        draw.setWinnerCount(1);
        raffleService.draw(RAFFLE_ID, draw);
        return raffleWinnerRepository.findBySaleEventIdOrderByCreatedAtAsc(RAFFLE_ID).get(0);
    }

    /**
     * 두 인스턴스의 만료 작업이 같은 제안을 함께 집은 상황. 이벤트 행을 먼저 잠가 둘 다 락 앞에서 기다리게 한 뒤
     * 풀어 준다.
     *
     * @return 만료를 처리했다고 답한 인스턴스 수
     */
    private long expireOnTwoInstances(String eventId, Callable<Boolean> expiry) throws Exception {
        ExecutorService instances = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> results = new TransactionTemplate(transactionManager).execute(status -> {
                saleEventRepository.findByIdForUpdate(eventId).orElseThrow();
                List<Future<Boolean>> started = List.of(instances.submit(expiry), instances.submit(expiry));
                awaitLockWaiters(2);
                return started;
            });
            long handled = 0;
            for (Future<Boolean> result : results) {
                if (result.get(30, TimeUnit.SECONDS)) {
                    handled++;
                }
            }
            return handled;
        } finally {
            instances.shutdownNow();
        }
    }

    private void awaitLockWaiters(int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
                    Integer.class);
            if (waiting != null && waiting >= expected) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        throw new AssertionError("Expiry workers did not reach the event lock");
    }

    private boolean expire(AuctionSettlement offer) {
        return auctionService.expireWinnerOffer(offer.getSettlementId(), offer.getCheckoutExpiresAt().plusSeconds(1));
    }

    private boolean expire(RaffleWinner offer) {
        return raffleService.expireWinnerOffer(offer.getWinnerId(), offer.getCheckoutExpiresAt().plusSeconds(1));
    }

    /** InventoryReconciliationJob의 만료 정리가 낙찰 만료 작업보다 먼저 돈 경우와 같다. */
    private void releaseLikeCleanupJob(String reservationId) {
        assertTrue(inventoryHoldService.release(reservationId, "CANCELLED"));
    }

    /** 테스트 설정은 재조정 작업을 끄므로 같은 빈 구성으로 직접 만들어 동기화 단계만 돌린다. */
    private void reconcileSyncIssues() {
        // 한 번에 처리하는 수가 정해져 있으므로 다른 테스트가 남긴 기록보다 먼저 처리되게 한다.
        jdbcTemplate.update("update inventory_sync_issues set updated_at = updated_at - interval '1 year' "
                + "where product_id in (?, ?)", AUCTION_PRODUCT, RAFFLE_PRODUCT);
        ReflectionTestUtils.invokeMethod(
                beanFactory.createBean(InventoryReconciliationJob.class), "reconcileSyncIssues");
    }

    /** 커밋 직후 Redis 반영이 실패한 상태로 되돌린다. */
    private void undoRedisHandOver(String expiredReservationId, String nextReservationId) {
        redisTemplate.opsForHash().put("inventory:reservation:" + expiredReservationId, "status", "RESERVED");
        redisTemplate.delete("inventory:reservation:" + nextReservationId);
    }

    private ReservationWorkflowCommand paymentOf(AuctionSettlement offer) {
        String reservationId = offer.getInventoryReservationId();
        return ReservationWorkflowCommand.from("WF-" + reservationId, reservationId, "ORD-" + reservationId,
                "PAY-" + reservationId, CompleteReservationRequest.builder()
                        .productId(AUCTION_PRODUCT).customerId(offer.getCustomerId()).quantity(1)
                        .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                                .amount(new BigDecimal("8600000.00")).currency("KRW").paymentMethod("CREDIT_CARD")
                                .build())
                        .build());
    }

    private List<AuctionSettlement> offers() {
        return settlementRepository.findBySaleEventIdOrderByOfferSequenceAsc(AUCTION_ID);
    }

    private void assertHandedOver(String productId, String expiredReservationId, String nextReservationId) {
        assertEquals("EXPIRED", reservationRepository.findById(expiredReservationId).orElseThrow().getStatus());
        assertEquals("RESERVED", reservationRepository.findById(nextReservationId).orElseThrow().getStatus());
        assertEquals("CANCELLED", redisStatus(expiredReservationId));
        assertEquals("RESERVED", redisStatus(nextReservationId));
        assertStock(productId, 0, 1);
    }

    private void assertPaidAfterTwoHandOvers(AuctionSettlement first, AuctionSettlement second,
                                             AuctionSettlement third) {
        assertEquals("CANCELLED", redisStatus(first.getInventoryReservationId()));
        assertEquals("CANCELLED", redisStatus(second.getInventoryReservationId()));
        assertEquals("CONFIRMED", redisStatus(third.getInventoryReservationId()));
        assertEquals("CONFIRMED",
                reservationRepository.findById(third.getInventoryReservationId()).orElseThrow().getStatus());
        assertStock(AUCTION_PRODUCT, 0, 0);
    }

    private void assertSyncIssues(String status, int count) {
        assertEquals(Collections.nCopies(count, status), syncIssueRepository.findAll().stream()
                .filter(issue -> AUCTION_PRODUCT.equals(issue.getProductId()))
                .map(InventorySyncIssue::getStatus)
                .toList());
    }

    private void assertCanBeConfirmed(String productId, String reservationId) {
        inventoryHoldService.confirm(reservationId, "ORDER-" + reservationId, "PAYMENT-" + reservationId);
        assertStock(productId, 0, 0);
    }

    private String redisStatus(String reservationId) {
        Object status = redisTemplate.opsForHash().get("inventory:reservation:" + reservationId, "status");
        return status == null ? null : status.toString();
    }

    private void assertStock(String productId, int available, int reserved) {
        Inventory inventory = inventoryRepository.findById(productId).orElseThrow();
        Map<String, Object> redis = resourceReservationService.getResourceStatus("inventory:" + productId);
        assertEquals(available, inventory.getAvailableQuantity(), "DB available");
        assertEquals(reserved, inventory.getReservedQuantity(), "DB reserved");
        assertEquals(available, Integer.parseInt(redis.get("available").toString()), "Redis available");
        assertEquals(reserved, Integer.parseInt(redis.get("reserved").toString()), "Redis reserved");
    }

    private void stock(String productId, int total, int databaseAvailable, int redisAvailable) {
        Inventory inventory = inventoryRepository.findById(productId).orElseThrow();
        inventory.setTotalQuantity(total);
        inventory.setAvailableQuantity(databaseAvailable);
        inventory.setReservedQuantity(0);
        inventoryRepository.save(inventory);
        resourceReservationService.initializeResource("inventory:" + productId, redisAvailable, redisAvailable);
    }

    private void clearEvents() {
        settlementRepository.deleteAll();
        auctionBidRepository.deleteAll();
        raffleWinnerRepository.deleteAll();
        raffleEntryRepository.deleteAll();
        redisTemplate.delete("raffle:entries:" + RAFFLE_ID);
        for (String productId : List.of(AUCTION_PRODUCT, RAFFLE_PRODUCT)) {
            reservationRepository.deleteAll(reservationRepository.findByProductId(productId));
            syncIssueRepository.deleteAll(syncIssueRepository.findAll().stream()
                    .filter(issue -> productId.equals(issue.getProductId()))
                    .toList());
        }

        SaleEvent auction = saleEventRepository.findById(AUCTION_ID).orElseThrow();
        auction.setPrice(new BigDecimal("8500000.00"));
        auction.setMinBidIncrement(new BigDecimal("100000.00"));
        auction.setReservePrice(new BigDecimal("8500000.00"));
        auction.setCloseReason(null);
        reopen(auction);
        reopen(saleEventRepository.findById(RAFFLE_ID).orElseThrow());
    }

    private void reopen(SaleEvent event) {
        event.setStatus(SaleEventStatus.LIVE);
        event.setStartsAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        event.setEndsAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30));
        saleEventRepository.save(event);
        listingRepository.findById(event.getListingId()).ifPresent(listing -> {
            listing.setStatus(ListingStatus.ACTIVE);
            listingRepository.save(listing);
        });
    }
}
