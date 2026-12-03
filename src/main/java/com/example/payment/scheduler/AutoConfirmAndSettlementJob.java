package com.example.payment.scheduler;

import com.example.payment.application.service.MarketplaceOrderService;
import com.example.payment.application.service.SellerPayoutService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Periodically auto-confirms due SHIPPED/DELIVERED orders past their confirmation window
 * and submits READY_FOR_RELEASE scheduled payouts whose payout date has arrived.
 */
@Component
@ConditionalOnProperty(
        name = "app.payout.auto-settlement-enabled",
        havingValue = "true",
        matchIfMissing = false
)
@RequiredArgsConstructor
@Slf4j
public class AutoConfirmAndSettlementJob {

    private final MarketplaceOrderService marketplaceOrderService;
    private final SellerPayoutService sellerPayoutService;

    @Scheduled(
            fixedDelayString = "${app.payout.auto-settlement-interval-ms:60000}",
            initialDelayString = "${app.payout.auto-settlement-initial-delay-ms:30000}"
    )
    public void runSettlementCycle() {
        int confirmed = marketplaceOrderService.autoConfirmDueOrders(LocalDateTime.now());
        int released = sellerPayoutService.releaseDueScheduledPayouts(LocalDate.now());
        if (confirmed > 0 || released > 0) {
            log.info("Auto settlement cycle finished: autoConfirmedOrders={}, submittedPayouts={}",
                    confirmed, released);
        }
    }
}
