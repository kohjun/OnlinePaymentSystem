package com.example.payment;

import com.example.payment.application.service.AuctionService;
import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.model.marketplace.AuctionBidStatus;
import com.example.payment.domain.model.marketplace.AuctionCloseReason;
import com.example.payment.domain.model.marketplace.ListingStatus;
import com.example.payment.domain.model.marketplace.SaleEvent;
import com.example.payment.domain.model.marketplace.SaleEventStatus;
import com.example.payment.domain.repository.AuctionBidRepository;
import com.example.payment.domain.repository.AuctionSettlementRepository;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.InventorySyncIssueRepository;
import com.example.payment.domain.repository.MarketplaceListingRepository;
import com.example.payment.domain.repository.SaleEventRepository;
import com.example.payment.infrastructure.security.CommerceActor;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.AuctionBidRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 재고가 없는 경매의 마감. 예외를 잡아 INVENTORY_UNAVAILABLE로 마감하는 경로는
 * 트랜잭션 프록시를 거쳐야만 깨지므로 목 기반 단위 테스트로는 드러나지 않는다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class AuctionCloseWithoutInventoryIntegrationTest extends TestcontainersIntegrationSupport {

    private static final String EVENT_ID = "EVT-AUCTION-ROLEX";
    private static final String PRODUCT_ID = "AUCTION-ROLEX";
    private static final String INVENTORY_KEY = "inventory:" + PRODUCT_ID;

    @Autowired private AuctionService auctionService;
    @Autowired private InventoryHoldService inventoryHoldService;
    @Autowired private ResourceReservationService resourceReservationService;
    @Autowired private SaleEventRepository saleEventRepository;
    @Autowired private MarketplaceListingRepository listingRepository;
    @Autowired private AuctionBidRepository auctionBidRepository;
    @Autowired private AuctionSettlementRepository auctionSettlementRepository;
    @Autowired private InventoryRepository inventoryRepository;
    @Autowired private InventoryReservationRecordRepository reservationRepository;
    @Autowired private InventorySyncIssueRepository syncIssueRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeEach
    @AfterEach
    void resetAuction() {
        auctionSettlementRepository.deleteAll();
        auctionBidRepository.deleteAll();
        syncIssueRepository.deleteAll(syncIssueRepository.findAll().stream()
                .filter(issue -> PRODUCT_ID.equals(issue.getProductId()))
                .toList());
        stock(1, 1);

        SaleEvent auction = saleEventRepository.findById(EVENT_ID).orElseThrow();
        auction.setStatus(SaleEventStatus.LIVE);
        auction.setCloseReason(null);
        auction.setStartsAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        auction.setEndsAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30));
        auction.setPrice(new BigDecimal("8500000.00"));
        auction.setMinBidIncrement(new BigDecimal("100000.00"));
        auction.setReservePrice(new BigDecimal("8500000.00"));
        saleEventRepository.save(auction);
        listingRepository.findById(auction.getListingId()).ifPresent(listing -> {
            listing.setStatus(ListingStatus.ACTIVE);
            listingRepository.save(listing);
        });
    }

    @Test
    void closesAsInventoryUnavailableWhenStockIsGone() {
        String bidId = placeBid();
        stock(0, 0);

        var response = auctionService.closeDueAuction(EVENT_ID);

        assertEquals(AuctionCloseReason.INVENTORY_UNAVAILABLE, response.getCloseReason());
        assertClosedWithoutWinner(bidId);
        assertStock(0, 0);

        // 자동 마감이 다시 돌아도 결과가 바뀌지 않는다.
        auctionService.closeDueAuction(EVENT_ID);
        assertClosedWithoutWinner(bidId);
        assertStock(0, 0);
    }

    @Test
    void returnsRedisHoldWhenOnlyDatabaseStockIsGone() {
        String bidId = placeBid();
        stock(0, 1);

        auctionService.closeDueAuction(EVENT_ID);

        assertClosedWithoutWinner(bidId);
        // 마감은 커밋되므로 롤백 콜백은 돌지 않는다. 그래도 잡았던 수량은 남지 않아야 한다.
        assertStock(0, 1);
        assertNoSyncIssue();
    }

    @Test
    void callerRollbackAfterInsufficientStockReturnsRedisHoldOnce() {
        stock(0, 1);

        // 즉시 결제 intent처럼 재고 부족을 다른 예외로 바꿔 트랜잭션을 롤백시키는 호출자.
        IllegalStateException soldOut = assertThrows(IllegalStateException.class,
                () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    try {
                        inventoryHoldService.hold("HOLD-ROLLBACK-" + System.nanoTime(), PRODUCT_ID, "CUST-1", 1,
                                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10),
                                "DIRECT_INTENT", "TOSS_INTENT", "INTENT-1");
                    } catch (InventoryHoldService.InsufficientInventoryException unavailable) {
                        throw new IllegalStateException("SOLD_OUT", unavailable);
                    }
                }));

        assertEquals("SOLD_OUT", soldOut.getMessage());
        assertStock(0, 1);
        assertNoSyncIssue();
    }

    private String placeBid() {
        AuctionBidRequest request = new AuctionBidRequest();
        request.setBidAmount(new BigDecimal("8600000.00"));
        return auctionService.placeBid(EVENT_ID, new CommerceActor("USER-1", "CUST-1"), request).getBidId();
    }

    private void assertClosedWithoutWinner(String bidId) {
        SaleEvent closed = saleEventRepository.findById(EVENT_ID).orElseThrow();
        assertEquals(SaleEventStatus.ENDED, closed.getStatus());
        assertEquals(AuctionCloseReason.INVENTORY_UNAVAILABLE, closed.getCloseReason());
        assertEquals(AuctionBidStatus.CANCELLED,
                auctionBidRepository.findById(bidId).orElseThrow().getStatus());
        assertTrue(auctionSettlementRepository.findBySaleEventIdOrderByOfferSequenceAsc(EVENT_ID).isEmpty());
        assertEquals(0, reservationRepository.countByProductIdAndStatus(PRODUCT_ID, "RESERVED"));
    }

    private void assertNoSyncIssue() {
        assertTrue(syncIssueRepository.findAll().stream()
                .noneMatch(issue -> PRODUCT_ID.equals(issue.getProductId())));
    }

    private void stock(int databaseAvailable, int redisAvailable) {
        Inventory inventory = inventoryRepository.findById(PRODUCT_ID).orElseThrow();
        inventory.setTotalQuantity(1);
        inventory.setAvailableQuantity(databaseAvailable);
        inventory.setReservedQuantity(0);
        inventoryRepository.save(inventory);
        resourceReservationService.initializeResource(INVENTORY_KEY, redisAvailable, redisAvailable);
    }

    private void assertStock(int databaseAvailable, int redisAvailable) {
        Inventory inventory = inventoryRepository.findById(PRODUCT_ID).orElseThrow();
        Map<String, Object> redis = resourceReservationService.getResourceStatus(INVENTORY_KEY);
        assertEquals(databaseAvailable, inventory.getAvailableQuantity(), "DB available");
        assertEquals(0, inventory.getReservedQuantity(), "DB reserved");
        assertEquals(redisAvailable, Integer.parseInt(redis.get("available").toString()), "Redis available");
        assertEquals(0, Integer.parseInt(redis.get("reserved").toString()), "Redis reserved");
    }
}
