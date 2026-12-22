package com.example.payment.scheduler;

import com.example.payment.application.service.MarketplaceOrderService;
import com.example.payment.application.service.SellerPayoutService;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AutoConfirmAndSettlementJobTest {

    @Test
    void duePayoutsAreSubmittedEvenWhenAutoConfirmationFails() {
        MarketplaceOrderService orders = mock(MarketplaceOrderService.class);
        SellerPayoutService payouts = mock(SellerPayoutService.class);
        when(orders.autoConfirmDueOrders(any())).thenThrow(new IllegalStateException("database unavailable"));

        new AutoConfirmAndSettlementJob(orders, payouts).runSettlementCycle();

        verify(payouts).releaseDueScheduledPayouts(any());
    }
}
