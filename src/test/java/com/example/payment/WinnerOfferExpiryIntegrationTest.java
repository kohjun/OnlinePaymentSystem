package com.example.payment;

import com.example.payment.application.service.AuctionService;
import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.MarketplaceNotificationService;
import com.example.payment.application.service.RaffleService;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.model.marketplace.AuctionBidStatus;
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
import com.example.payment.domain.repository.MarketplaceListingRepository;
import com.example.payment.domain.repository.RaffleEntryRepository;
import com.example.payment.domain.repository.RaffleWinnerRepository;
import com.example.payment.domain.repository.SaleEventRepository;
import com.example.payment.infrastructure.security.CommerceActor;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.AuctionBidRequest;
import com.example.payment.presentation.dto.request.RaffleDrawRequest;
import com.example.payment.presentation.dto.request.RaffleEntryRequest;
import com.example.payment.scheduler.WinnerOfferExpiryJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * 결제 기한이 지난 경매 낙찰과 래플 당첨이 다음 순위로 넘어가는 과정을 실제 PostgreSQL과 Redis로 확인한다.
 * 재고 1개짜리 상품에서 두 저장소의 수량이 매 단계 같은지 함께 본다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        // 5초마다 도는 작업이 테스트가 만든 중간 상태를 먼저 처리하지 않게 한다. 만료 작업은 직접 호출한다.
        "app.marketplace.winner-offer-expiry-enabled=false",
        "app.marketplace.lifecycle.enabled=false",
        "app.auction.auto-close-enabled=false"
})
class WinnerOfferExpiryIntegrationTest extends TestcontainersIntegrationSupport {

    private static final String AUCTION_EVENT_ID = "EVT-AUCTION-ROLEX";
    private static final String AUCTION_PRODUCT_ID = "AUCTION-ROLEX";
    private static final String RAFFLE_EVENT_ID = "EVT-DRAW-NIKE";
    private static final String RAFFLE_PRODUCT_ID = "DRAW-NIKE";

    @Autowired
    private AuctionService auctionService;

    @Autowired
    private RaffleService raffleService;

    @Autowired
    private InventoryHoldService inventoryHoldService;

    @Autowired
    private ResourceReservationService resourceReservationService;

    @Autowired
    private SaleEventRepository saleEventRepository;

    @Autowired
    private MarketplaceListingRepository listingRepository;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private InventoryReservationRecordRepository reservationRepository;

    @Autowired
    private AuctionBidRepository auctionBidRepository;

    @Autowired
    private AuctionSettlementRepository auctionSettlementRepository;

    @Autowired
    private RaffleEntryRepository raffleEntryRepository;

    @Autowired
    private RaffleWinnerRepository raffleWinnerRepository;

    @MockitoSpyBean
    private MarketplaceNotificationService notificationService;

    private final Map<String, Integer> originalStock = new HashMap<>();

    @BeforeEach
    void openAuctionAndRaffleWithSingleUnit() {
        clearOffers();
        openEvent(AUCTION_EVENT_ID);
        openEvent(RAFFLE_EVENT_ID);
        for (String productId : List.of(AUCTION_PRODUCT_ID, RAFFLE_PRODUCT_ID)) {
            originalStock.put(productId, inventoryRepository.findById(productId).orElseThrow().getTotalQuantity());
            setStock(productId, 1);
        }
    }

    @AfterEach
    void restoreSharedFixtures() {
        clearOffers();
        originalStock.forEach(this::setStock);
    }

    @Test
    void expiredAuctionOfferPassesToNextBidderAndReturnsStockWhenNobodyIsLeft() {
        bid("AUCTION-FIRST", "8600000");
        bid("AUCTION-SECOND", "8700000");
        auctionService.closeDueAuction(AUCTION_EVENT_ID);
        AuctionSettlement first = latestSettlement();
        assertEquals("AUCTION-SECOND", first.getCustomerId());
        assertStock(AUCTION_PRODUCT_ID, 0, 1);

        assertTrue(expireAuctionOffer(first));

        assertEquals(AuctionSettlementStatus.EXPIRED, settlement(first).getStatus());
        AuctionSettlement second = latestSettlement();
        assertEquals("AUCTION-FIRST", second.getCustomerId());
        assertEquals(AuctionSettlementStatus.AWAITING_PAYMENT, second.getStatus());
        assertEquals(2, second.getOfferSequence());
        assertEquals("EXPIRED", holdStatus(first.getInventoryReservationId()));
        assertEquals("RESERVED", holdStatus(second.getInventoryReservationId()));
        assertStock(AUCTION_PRODUCT_ID, 0, 1);

        // 다음 순위가 더 없으면 재고가 판매 가능 상태로 돌아온다.
        assertTrue(expireAuctionOffer(second));

        assertEquals(AuctionSettlementStatus.EXPIRED, settlement(second).getStatus());
        assertEquals(2, auctionSettlementRepository
                .findBySaleEventIdOrderByOfferSequenceAsc(AUCTION_EVENT_ID).size());
        assertStock(AUCTION_PRODUCT_ID, 1, 0);
    }

    @Test
    void expiredRaffleOfferPassesToNextEntryAndReturnsStockWhenNobodyIsLeft() {
        enter("RAFFLE-A");
        enter("RAFFLE-B");
        draw(1);
        RaffleWinner first = pendingWinner();
        assertStock(RAFFLE_PRODUCT_ID, 0, 1);

        assertTrue(expireRaffleOffer(first));

        assertEquals(RaffleCheckoutStatus.EXPIRED, winner(first).getCheckoutStatus());
        assertEquals(RaffleEntryStatus.NOT_SELECTED, entryStatus(first.getCustomerId()));
        RaffleWinner second = pendingWinner();
        assertNotEquals(first.getCustomerId(), second.getCustomerId());
        assertEquals(2, second.getOfferSequence());
        assertEquals(RaffleEntryStatus.WINNER, entryStatus(second.getCustomerId()));
        assertEquals("EXPIRED", holdStatus(first.getInventoryReservationId()));
        assertEquals("RESERVED", holdStatus(second.getInventoryReservationId()));
        assertStock(RAFFLE_PRODUCT_ID, 0, 1);

        assertTrue(expireRaffleOffer(second));

        assertEquals(RaffleCheckoutStatus.EXPIRED, winner(second).getCheckoutStatus());
        assertEquals(2, raffleWinnerRepository.countBySaleEventId(RAFFLE_EVENT_ID));
        assertStock(RAFFLE_PRODUCT_ID, 1, 0);
    }

    @Test
    void successorCanPayForTheInheritedUnit() {
        bid("AUCTION-FIRST", "8600000");
        bid("AUCTION-SECOND", "8700000");
        auctionService.closeDueAuction(AUCTION_EVENT_ID);
        expireAuctionOffer(latestSettlement());
        AuctionSettlement successor = latestSettlement();

        inventoryHoldService.claim(successor.getInventoryReservationId(), "INTENT-SUCCESSOR",
                AUCTION_PRODUCT_ID, "AUCTION-FIRST", 1);
        inventoryHoldService.confirm(successor.getInventoryReservationId(), null, null);

        assertEquals("CONFIRMED", holdStatus(successor.getInventoryReservationId()));
        assertStock(AUCTION_PRODUCT_ID, 0, 0);
    }

    @Test
    void auctionOfferExpiresWithoutSuccessorWhenReleasedStockWasSoldElsewhere() {
        bid("AUCTION-FIRST", "8600000");
        bid("AUCTION-SECOND", "8700000");
        auctionService.closeDueAuction(AUCTION_EVENT_ID);
        AuctionSettlement first = latestSettlement();
        sellReleasedUnitElsewhere(first.getInventoryReservationId(), AUCTION_PRODUCT_ID);

        assertTrue(expireAuctionOffer(first));

        assertEquals(AuctionSettlementStatus.EXPIRED, settlement(first).getStatus());
        assertEquals(1, auctionSettlementRepository
                .findBySaleEventIdOrderByOfferSequenceAsc(AUCTION_EVENT_ID).size());
        assertEquals(List.of(AuctionBidStatus.OFFER_EXPIRED, AuctionBidStatus.OUTBID), auctionBidRepository
                .findBySaleEventIdOrderByBidAmountDescCreatedAtAsc(AUCTION_EVENT_ID).stream()
                .map(bid -> bid.getStatus()).toList());
        assertStock(AUCTION_PRODUCT_ID, 0, 1);
    }

    @Test
    void raffleOfferExpiresWithoutSuccessorWhenReleasedStockWasSoldElsewhere() {
        enter("RAFFLE-A");
        enter("RAFFLE-B");
        draw(1);
        RaffleWinner first = pendingWinner();
        String waiting = "RAFFLE-A".equals(first.getCustomerId()) ? "RAFFLE-B" : "RAFFLE-A";
        sellReleasedUnitElsewhere(first.getInventoryReservationId(), RAFFLE_PRODUCT_ID);

        assertTrue(expireRaffleOffer(first));

        assertEquals(RaffleCheckoutStatus.EXPIRED, winner(first).getCheckoutStatus());
        assertEquals(1, raffleWinnerRepository.countBySaleEventId(RAFFLE_EVENT_ID));
        assertEquals(RaffleEntryStatus.WAITLISTED, entryStatus(waiting));
        assertStock(RAFFLE_PRODUCT_ID, 0, 1);
    }

    @Test
    void successorTakesStockThatWasReleasedBeforeTheOfferExpired() {
        bid("AUCTION-FIRST", "8600000");
        bid("AUCTION-SECOND", "8700000");
        auctionService.closeDueAuction(AUCTION_EVENT_ID);
        AuctionSettlement first = latestSettlement();
        // 당첨자가 결제창을 닫으면 결제 기한 전이라도 선점이 먼저 풀린다.
        assertTrue(inventoryHoldService.release(first.getInventoryReservationId(), "CANCELLED"));
        assertStock(AUCTION_PRODUCT_ID, 1, 0);

        assertTrue(expireAuctionOffer(first));

        assertEquals("AUCTION-FIRST", latestSettlement().getCustomerId());
        assertStock(AUCTION_PRODUCT_ID, 0, 1);
    }

    @Test
    void rolledBackHandoverKeepsStockAndTheNextRunFinishesIt() {
        bid("AUCTION-FIRST", "8600000");
        bid("AUCTION-SECOND", "8700000");
        auctionService.closeDueAuction(AUCTION_EVENT_ID);
        AuctionSettlement first = latestSettlement();
        doThrow(new IllegalStateException("stopped before commit")).when(notificationService).notifyCustomer(
                eq("AUCTION-FIRST"), eq("AUCTION_WINNER_OFFERED"), any(), any(), any(), any(), any());

        assertThrows(IllegalStateException.class, () -> expireAuctionOffer(first));

        assertEquals(AuctionSettlementStatus.AWAITING_PAYMENT, settlement(first).getStatus());
        assertEquals("RESERVED", holdStatus(first.getInventoryReservationId()));
        assertEquals(1, auctionSettlementRepository
                .findBySaleEventIdOrderByOfferSequenceAsc(AUCTION_EVENT_ID).size());
        assertStock(AUCTION_PRODUCT_ID, 0, 1);

        reset(notificationService);
        new WinnerOfferExpiryJob(auctionSettlementRepository, raffleWinnerRepository, auctionService, raffleService)
                .transferExpiredOffers();

        assertEquals(AuctionSettlementStatus.EXPIRED, settlement(first).getStatus());
        AuctionSettlement second = latestSettlement();
        assertEquals("AUCTION-FIRST", second.getCustomerId());
        assertStock(AUCTION_PRODUCT_ID, 0, 1);

        assertTrue(expireAuctionOffer(second));
        assertStock(AUCTION_PRODUCT_ID, 1, 0);
    }

    @Test
    void offerWithPaymentInProgressIsLeftUntouched() {
        bid("AUCTION-FIRST", "8600000");
        bid("AUCTION-SECOND", "8700000");
        auctionService.closeDueAuction(AUCTION_EVENT_ID);
        AuctionSettlement first = latestSettlement();
        var hold = reservationRepository.findById(first.getInventoryReservationId()).orElseThrow();
        hold.setAuthorizationState("STARTED");
        hold.setAuthorizationStartedAt(LocalDateTime.now(ZoneOffset.UTC));
        reservationRepository.save(hold);

        assertFalse(expireAuctionOffer(first));

        assertEquals(AuctionSettlementStatus.AWAITING_PAYMENT, settlement(first).getStatus());
        assertEquals("RESERVED", holdStatus(first.getInventoryReservationId()));
        assertStock(AUCTION_PRODUCT_ID, 0, 1);
    }

    @Test
    void concurrentWorkersCreateOnlyOneSuccessor() throws Exception {
        // 재고가 남아 있어도 만료 한 건은 다음 순위 한 명에게만 넘어가야 한다.
        setStock(RAFFLE_PRODUCT_ID, 5);
        for (int index = 0; index < 6; index++) {
            enter("RAFFLE-" + index);
        }
        draw(1);
        RaffleWinner first = pendingWinner();
        LocalDateTime now = makeRaffleOfferOverdue(first);

        int workers = 4;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Boolean> worker = () -> {
            start.await();
            return raffleService.expireWinnerOffer(first.getWinnerId(), now);
        };
        List<Future<Boolean>> results = java.util.stream.IntStream.range(0, workers)
                .mapToObj(ignored -> executor.submit(worker)).toList();
        start.countDown();
        int completed = 0;
        for (Future<Boolean> result : results) {
            completed += result.get(60, TimeUnit.SECONDS) ? 1 : 0;
        }
        executor.shutdown();

        assertEquals(1, completed);
        assertEquals(2, raffleWinnerRepository.countBySaleEventId(RAFFLE_EVENT_ID));
        assertStock(RAFFLE_PRODUCT_ID, 4, 1);
    }

    private void bid(String customerId, String amount) {
        AuctionBidRequest request = new AuctionBidRequest();
        request.setBidAmount(new BigDecimal(amount));
        request.setIdempotencyKey(UUID.randomUUID().toString());
        auctionService.placeBid(AUCTION_EVENT_ID, new CommerceActor("USER-" + customerId, customerId), request);
    }

    private void enter(String customerId) {
        RaffleEntryRequest request = new RaffleEntryRequest();
        request.setIdempotencyKey(UUID.randomUUID().toString());
        raffleService.enter(RAFFLE_EVENT_ID, new CommerceActor("USER-" + customerId, customerId), request);
    }

    private void draw(int winnerCount) {
        RaffleDrawRequest request = new RaffleDrawRequest();
        request.setWinnerCount(winnerCount);
        raffleService.draw(RAFFLE_EVENT_ID, request);
    }

    private boolean expireAuctionOffer(AuctionSettlement settlement) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        AuctionSettlement overdue = settlement(settlement);
        overdue.setCheckoutExpiresAt(now.minusSeconds(1));
        auctionSettlementRepository.save(overdue);
        return auctionService.expireWinnerOffer(settlement.getSettlementId(), now);
    }

    private boolean expireRaffleOffer(RaffleWinner winner) {
        return raffleService.expireWinnerOffer(winner.getWinnerId(), makeRaffleOfferOverdue(winner));
    }

    private LocalDateTime makeRaffleOfferOverdue(RaffleWinner winner) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        RaffleWinner overdue = winner(winner);
        overdue.setCheckoutExpiresAt(now.minusSeconds(1));
        raffleWinnerRepository.save(overdue);
        return now;
    }

    private void sellReleasedUnitElsewhere(String reservationId, String productId) {
        assertTrue(inventoryHoldService.release(reservationId, "CANCELLED"));
        String otherId = "OTHER-" + UUID.randomUUID();
        inventoryHoldService.hold(otherId, productId, "OTHER-CUSTOMER", 1,
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10), "DIRECT_INTENT", "TEST_SALE", otherId);
    }

    private AuctionSettlement latestSettlement() {
        return auctionSettlementRepository
                .findFirstBySaleEventIdOrderByOfferSequenceDesc(AUCTION_EVENT_ID).orElseThrow();
    }

    private AuctionSettlement settlement(AuctionSettlement settlement) {
        return auctionSettlementRepository.findById(settlement.getSettlementId()).orElseThrow();
    }

    private RaffleWinner pendingWinner() {
        List<RaffleWinner> pending = raffleWinnerRepository.findBySaleEventIdOrderByCreatedAtAsc(RAFFLE_EVENT_ID)
                .stream().filter(winner -> winner.getCheckoutStatus() == RaffleCheckoutStatus.PENDING).toList();
        assertEquals(1, pending.size());
        return pending.get(0);
    }

    private RaffleWinner winner(RaffleWinner winner) {
        return raffleWinnerRepository.findById(winner.getWinnerId()).orElseThrow();
    }

    private RaffleEntryStatus entryStatus(String customerId) {
        return raffleEntryRepository.findBySaleEventIdAndCustomerId(RAFFLE_EVENT_ID, customerId)
                .orElseThrow().getStatus();
    }

    private String holdStatus(String reservationId) {
        return reservationRepository.findById(reservationId).orElseThrow().getStatus();
    }

    private void assertStock(String productId, int available, int reserved) {
        Inventory inventory = inventoryRepository.findById(productId).orElseThrow();
        assertEquals(List.of(available, reserved),
                List.of(inventory.getAvailableQuantity(), inventory.getReservedQuantity()), "PostgreSQL " + productId);
        Map<String, Object> redis = resourceReservationService.getResourceStatus("inventory:" + productId);
        assertEquals(List.of(available, reserved),
                List.of(((Number) redis.get("available")).intValue(), ((Number) redis.get("reserved")).intValue()),
                "Redis " + productId);
    }

    private void setStock(String productId, int quantity) {
        Inventory inventory = inventoryRepository.findById(productId).orElseThrow();
        inventory.setTotalQuantity(quantity);
        inventory.setAvailableQuantity(quantity);
        inventory.setReservedQuantity(0);
        inventoryRepository.save(inventory);
        resourceReservationService.initializeResource("inventory:" + productId, quantity, quantity);
    }

    private void openEvent(String eventId) {
        SaleEvent event = saleEventRepository.findById(eventId).orElseThrow();
        event.setStatus(SaleEventStatus.LIVE);
        event.setCloseReason(null);
        event.setStartsAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        event.setEndsAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30));
        if (AUCTION_EVENT_ID.equals(eventId)) {
            event.setPrice(new BigDecimal("8500000.00"));
            event.setMinBidIncrement(new BigDecimal("100000.00"));
            event.setReservePrice(new BigDecimal("8500000.00"));
        }
        saleEventRepository.save(event);
        listingRepository.findById(event.getListingId()).ifPresent(listing -> {
            listing.setStatus(ListingStatus.ACTIVE);
            listingRepository.save(listing);
        });
    }

    private void clearOffers() {
        auctionSettlementRepository.deleteAll();
        auctionBidRepository.deleteAll();
        raffleWinnerRepository.deleteAll();
        raffleEntryRepository.deleteAll();
    }
}
