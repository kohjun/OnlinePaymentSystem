package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class SellerPayoutTransferMetricsTest {

    private final SellerPayoutTransferRepository transfers = mock(SellerPayoutTransferRepository.class);
    private final SellerPayoutRepository payouts = mock(SellerPayoutRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final SellerPayoutTransferMetrics metrics = new SellerPayoutTransferMetrics(transfers, payouts, registry);

    @Test
    void reportsUnknownAndRejectedTransfersUntilTheyAreResolved(CapturedOutput output) {
        unknownSince(LocalDateTime.now().minusMinutes(5));
        when(transfers.countByStatus(PayoutTransferStatus.UNKNOWN)).thenReturn(2L);
        metrics.refresh();
        assertEquals(2, gauge("everysale.payout.transfer.unknown"));
        assertFalse(output.getOut().contains("unknown results need operator review"));

        unknownSince(LocalDateTime.now().minusMinutes(31));
        when(payouts.countResendRequired()).thenReturn(1L);
        metrics.refresh();
        assertTrue(gauge("everysale.payout.transfer.unknown.oldest.seconds") >= 1860);
        assertEquals(1, gauge("everysale.payout.transfer.rejected"));
        assertTrue(output.getOut().contains("unknown results need operator review: count=2"));
        assertTrue(output.getOut().contains("need an operator decision: count=1"));

        when(transfers.countByStatus(PayoutTransferStatus.UNKNOWN)).thenReturn(0L);
        when(transfers.findByStatusOrderByCreatedAtAsc(eq(PayoutTransferStatus.UNKNOWN), any(Pageable.class))).thenReturn(List.of());
        when(payouts.countResendRequired()).thenReturn(0L);
        metrics.refresh();
        assertEquals(0, gauge("everysale.payout.transfer.unknown"));
        assertEquals(0, gauge("everysale.payout.transfer.unknown.oldest.seconds"));
        assertEquals(0, gauge("everysale.payout.transfer.rejected"));
    }

    private void unknownSince(LocalDateTime createdAt) {
        when(transfers.findByStatusOrderByCreatedAtAsc(eq(PayoutTransferStatus.UNKNOWN), any(Pageable.class)))
                .thenReturn(List.of(SellerPayoutTransfer.builder().createdAt(createdAt).build()));
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }
}
