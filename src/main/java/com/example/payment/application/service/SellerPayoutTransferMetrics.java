package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

/** 돈이 나갔는지 모르는 송금과 거절되어 멈춘 송금을 운영자가 화면을 열지 않아도 알 수 있게 한다. */
@Component
@Slf4j
public class SellerPayoutTransferMetrics {

    private static final long REVIEW_AFTER_SECONDS = 1800;

    private final SellerPayoutTransferRepository transfers;
    private final SellerPayoutRepository payouts;
    private final AtomicLong unknown = new AtomicLong();
    private final AtomicLong unknownOldest = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();

    public SellerPayoutTransferMetrics(SellerPayoutTransferRepository transfers, SellerPayoutRepository payouts,
                                       MeterRegistry registry) {
        this.transfers = transfers;
        this.payouts = payouts;
        registry.gauge("everysale.payout.transfer.unknown", unknown);
        registry.gauge("everysale.payout.transfer.unknown.oldest.seconds", unknownOldest);
        registry.gauge("everysale.payout.transfer.rejected", rejected);
    }

    @Scheduled(fixedDelayString = "${app.payout.transfer.metrics-delay-ms:60000}")
    public void refresh() {
        long unknownCount = transfers.countByStatus(PayoutTransferStatus.UNKNOWN);
        long oldestSeconds = transfers.findByStatusOrderByCreatedAtAsc(PayoutTransferStatus.UNKNOWN, PageRequest.of(0, 1))
                .stream()
                .mapToLong(transfer -> Math.max(0, Duration.between(transfer.getCreatedAt(), LocalDateTime.now()).getSeconds()))
                .findFirst()
                .orElse(0);
        unknown.set(unknownCount);
        unknownOldest.set(oldestSeconds);
        if (oldestSeconds >= REVIEW_AFTER_SECONDS) {
            log.warn("Payout transfers with unknown results need operator review: count={}, oldestSeconds={}",
                    unknownCount, oldestSeconds);
        }

        long rejectedCount = payouts.countResendRequired();
        if (rejectedCount > rejected.getAndSet(rejectedCount)) {
            log.warn("Rejected payout transfers need an operator decision: count={}", rejectedCount);
        }
    }
}
