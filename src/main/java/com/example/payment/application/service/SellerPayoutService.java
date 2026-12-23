package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.DisputeResolution;
import com.example.payment.domain.model.marketplace.MarketplaceOrder;
import com.example.payment.domain.model.marketplace.MarketplaceOrderStatus;
import com.example.payment.domain.model.marketplace.PayoutScheduleType;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.model.marketplace.SettlementStatement;
import com.example.payment.domain.model.marketplace.SettlementStatementStatus;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.domain.repository.SettlementStatementRepository;
import com.example.payment.presentation.dto.response.SellerPayoutResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
public class SellerPayoutService {

    private static final BigDecimal PLATFORM_FEE_RATE = new BigDecimal("0.10");

    private final SellerPayoutRepository sellerPayoutRepository;
    private final SellerPayoutAccountRepository sellerPayoutAccountRepository;
    private final SellerPayoutTransferCoordinator payoutTransferCoordinator;
    private SettlementFeePolicyService settlementFeePolicyService;
    private SellerPayoutTransferRepository sellerPayoutTransferRepository;
    private SettlementStatementRepository settlementStatementRepository;

    public SellerPayoutService(SellerPayoutRepository sellerPayoutRepository,
                               SellerPayoutAccountRepository sellerPayoutAccountRepository,
                               SellerPayoutTransferCoordinator payoutTransferCoordinator) {
        this.sellerPayoutRepository = sellerPayoutRepository;
        this.sellerPayoutAccountRepository = sellerPayoutAccountRepository;
        this.payoutTransferCoordinator = payoutTransferCoordinator;
    }

    @Autowired(required = false)
    public void setSettlementDependencies(SettlementFeePolicyService settlementFeePolicyService,
                                          SellerPayoutTransferRepository sellerPayoutTransferRepository,
                                          SettlementStatementRepository settlementStatementRepository) {
        this.settlementFeePolicyService = settlementFeePolicyService;
        this.sellerPayoutTransferRepository = sellerPayoutTransferRepository;
        this.settlementStatementRepository = settlementStatementRepository;
    }

    @Transactional
    public void createHeldPayout(String sellerId, String sourceType, String sourceId, BigDecimal grossAmount) {
        createHeldPayout(sellerId, sourceType, sourceId, grossAmount, null);
    }

    @Transactional
    public void createHeldPayout(String sellerId,
                                 String sourceType,
                                 String sourceId,
                                 BigDecimal grossAmount,
                                 String paymentMethod) {
        if (sellerPayoutRepository.existsBySourceTypeAndSourceId(sourceType, sourceId)) {
            return;
        }

        SettlementFeePolicyService policy = settlementFeePolicyService != null
                ? settlementFeePolicyService
                : new SettlementFeePolicyService(PLATFORM_FEE_RATE, 1);
        SettlementFeePolicyService.FeeBreakdown fees = policy.calculate(grossAmount, paymentMethod);
        PayoutScheduleType scheduleType = PayoutScheduleType.SCHEDULED;

        sellerPayoutRepository.save(SellerPayout.builder()
                .payoutId("PAYOUT-" + shortId())
                .sellerId(sellerId)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .paymentMethod(fees.paymentMethod())
                .grossAmount(fees.grossAmount())
                .pgFee(fees.pgFee())
                .pgFeeRate(fees.pgFeeRate())
                .platformFee(fees.platformFee())
                .platformFeeRate(fees.platformFeeRate())
                .feeVat(fees.feeVat())
                .netAmount(fees.netAmount())
                .feePolicyVersion(fees.policyVersion())
                .scheduleType(scheduleType)
                .scheduledPayoutDate(policy.defaultScheduledPayoutDate(scheduleType))
                .status(SellerPayoutStatus.HELD)
                .createdAt(LocalDateTime.now())
                .build());
    }

    @Transactional(readOnly = true)
    public List<SellerPayoutResponse> getSellerPayouts(String sellerId, SellerPayoutStatus status) {
        List<SellerPayout> payouts = status == null
                ? sellerPayoutRepository.findBySellerIdOrderByCreatedAtDesc(sellerId)
                : sellerPayoutRepository.findBySellerIdAndStatusOrderByCreatedAtDesc(sellerId, status);
        Map<String, SellerPayoutTransfer> transfersByPayout = loadTransfersByPayout(payouts);
        return payouts.stream()
                .map(payout -> toResponse(payout, transfersByPayout.get(payout.getPayoutId())))
                .toList();
    }

    public SellerPayoutResponse releasePayout(String sellerId, String payoutId) {
        SellerPayout payout = sellerPayoutRepository.findByPayoutIdAndSellerId(payoutId, sellerId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout not found: " + payoutId));
        return release(payout);
    }

    public SellerPayoutResponse releasePayout(String payoutId) {
        SellerPayout payout = sellerPayoutRepository.findById(payoutId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout not found: " + payoutId));
        return release(payout);
    }

    public int releaseDueScheduledPayouts(LocalDate today) {
        LocalDate effectiveDate = today != null ? today : LocalDate.now();
        List<SellerPayout> due = sellerPayoutRepository.findByStatusAndScheduledPayoutDateLessThanEqualOrderByCreatedAtAsc(
                SellerPayoutStatus.READY_FOR_RELEASE, effectiveDate);
        int processed = 0;
        for (SellerPayout payout : due) {
            try {
                if (sellerPayoutAccountRepository.existsBySellerIdAndStatus(
                        payout.getSellerId(), SellerPayoutAccountStatus.VERIFIED)) {
                    release(payout);
                    processed++;
                }
            } catch (PayoutTransferBlockedException blocked) {
                // 셀러 심사나 운영자 조치를 기다리는 건이다. 조건이 풀리면 다음 주기에 진행된다.
                log.debug("Scheduled payout is waiting: payoutId={}, code={}", payout.getPayoutId(), blocked.getCode());
            } catch (RuntimeException exception) {
                // Keep payout queued if seller account or gateway rejects/blocks.
                log.warn("Scheduled payout was not released: payoutId={}, reason={}",
                        payout.getPayoutId(), exception.getMessage());
            }
        }
        return processed;
    }

    @Transactional
    public SettlementStatement generateSellerStatement(String sellerId, LocalDate periodStart, LocalDate periodEnd) {
        if (settlementStatementRepository == null) {
            throw new IllegalStateException("Settlement statement repository is not configured");
        }
        LocalDate start = periodStart != null ? periodStart : LocalDate.now().withDayOfMonth(1);
        LocalDate end = periodEnd != null ? periodEnd : LocalDate.now();
        List<SellerPayout> released = sellerPayoutRepository
                .findBySellerIdAndStatusAndReleasedAtBetweenOrderByReleasedAtAsc(
                        sellerId, SellerPayoutStatus.RELEASED, start.atStartOfDay(), end.plusDays(1).atStartOfDay());

        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal pgFee = BigDecimal.ZERO;
        BigDecimal platformFee = BigDecimal.ZERO;
        BigDecimal feeVat = BigDecimal.ZERO;
        BigDecimal net = BigDecimal.ZERO;
        for (SellerPayout payout : released) {
            gross = gross.add(orZero(payout.getGrossAmount()));
            pgFee = pgFee.add(orZero(payout.getPgFee()));
            platformFee = platformFee.add(orZero(payout.getPlatformFee()));
            feeVat = feeVat.add(orZero(payout.getFeeVat()));
            net = net.add(orZero(payout.getNetAmount()));
        }

        SettlementStatement statement = settlementStatementRepository
                .findBySellerIdAndPeriodStartAndPeriodEnd(sellerId, start, end)
                .orElseGet(() -> SettlementStatement.builder()
                        .statementId("STMT-" + shortId())
                        .sellerId(sellerId)
                        .periodStart(start)
                        .periodEnd(end)
                        .currency("KRW")
                        .createdAt(LocalDateTime.now())
                        .build());

        statement.setPayoutCount(released.size());
        statement.setGrossAmount(gross);
        statement.setPgFeeAmount(pgFee);
        statement.setPlatformFeeAmount(platformFee);
        statement.setFeeVatAmount(feeVat);
        statement.setNetAmount(net);
        statement.setStatus(released.isEmpty() ? SettlementStatementStatus.GENERATED : SettlementStatementStatus.PAID);
        SettlementStatement saved = settlementStatementRepository.save(statement);
        for (SellerPayout payout : released) {
            if (payout.getStatementId() == null) {
                payout.setStatementId(saved.getStatementId());
                sellerPayoutRepository.save(payout);
            }
        }
        return saved;
    }

    @Transactional(readOnly = true)
    public List<SettlementStatement> getSellerStatements(String sellerId) {
        if (settlementStatementRepository == null) {
            return List.of();
        }
        return settlementStatementRepository.findBySellerIdOrderByPeriodEndDescCreatedAtDesc(sellerId);
    }

    private SellerPayoutResponse release(SellerPayout payout) {
        if (payout.getStatus() == SellerPayoutStatus.RELEASED) {
            return toResponse(payout);
        }
        if (payout.getStatus() != SellerPayoutStatus.READY_FOR_RELEASE) {
            throw new IllegalArgumentException("Only ready payouts can be released: " + payout.getPayoutId());
        }
        if (!sellerPayoutAccountRepository.existsBySellerIdAndStatus(payout.getSellerId(), SellerPayoutAccountStatus.VERIFIED)) {
            throw new IllegalArgumentException("Verified seller payout account is required before payout release: " + payout.getSellerId());
        }
        payoutTransferCoordinator.transfer(payout);
        return toResponse(sellerPayoutRepository.findById(payout.getPayoutId()).orElseThrow());
    }

    /** 거절이 확인된 송금을 운영자가 원인을 해결한 뒤 새 송금으로 다시 보낸다. */
    public SellerPayoutResponse resendRejectedPayout(String payoutId, String operatorId, String note) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("거절 원인과 조치 내용을 적어야 다시 보낼 수 있습니다.");
        }
        SellerPayout payout = sellerPayoutRepository.findById(payoutId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout not found: " + payoutId));
        if (payout.getStatus() != SellerPayoutStatus.READY_FOR_RELEASE) {
            throw new IllegalArgumentException("Only ready payouts can be resent: " + payoutId);
        }
        payoutTransferCoordinator.resendRejected(payout, operatorId, note.trim());
        return toResponse(sellerPayoutRepository.findById(payoutId).orElseThrow());
    }

    /** 결과를 기다리는 송금의 상태를 제공자에게 다시 묻는다. 송금을 새로 만들지 않는다. */
    public SellerPayoutTransfer recheckTransfer(String transferId) {
        return payoutTransferCoordinator.recheck(transferId);
    }

    @Transactional
    public SellerPayoutResponse markReadyForRelease(String sourceType, String sourceId) {
        SellerPayout payout = sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout source not found: " + sourceType + "/" + sourceId));
        if (payout.getStatus() == SellerPayoutStatus.RELEASED) {
            return toResponse(payout);
        }
        if (payout.getStatus() == SellerPayoutStatus.DISPUTED || payout.getStatus() == SellerPayoutStatus.CANCELLED
                || recoveryState(payout)) {
            throw new IllegalArgumentException("Payout cannot be marked ready from status " + payout.getStatus() + ": " + payout.getPayoutId());
        }
        payout.setStatus(SellerPayoutStatus.READY_FOR_RELEASE);
        if (payout.getScheduledPayoutDate() == null) {
            payout.setScheduledPayoutDate(LocalDate.now());
        }
        return toResponse(sellerPayoutRepository.save(payout));
    }

    // Called only after resolving the locked order; both ledgers must commit or roll back together.
    @Transactional(propagation = Propagation.MANDATORY)
    SellerPayoutResponse markReadyAfterDisputeResolution(MarketplaceOrder order) {
        if (order == null || order.getStatus() != MarketplaceOrderStatus.PAID
                || order.getDisputedAt() == null || order.getDisputeResolvedAt() == null
                || order.getDisputeResolution() != DisputeResolution.PAYOUT_READY
                || order.getDisputeResolvedBy() == null || order.getDisputeResolvedBy().isBlank()) {
            throw new IllegalArgumentException("A completed seller-favor dispute resolution is required.");
        }
        SellerPayout payout = sellerPayoutRepository.findBySourceForUpdate("MARKETPLACE_ORDER", order.getMarketplaceOrderId())
                .orElseThrow(() -> new IllegalArgumentException("Marketplace order payout not found."));
        if (payout.getStatus() != SellerPayoutStatus.DISPUTED) {
            throw new IllegalArgumentException("Dispute resolution cannot release payout from status " + payout.getStatus());
        }
        payout.setStatus(SellerPayoutStatus.READY_FOR_RELEASE);
        return toResponse(sellerPayoutRepository.save(payout));
    }

    @Transactional
    public SellerPayoutResponse markDisputed(String sourceType, String sourceId) {
        SellerPayout payout = sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout source not found: " + sourceType + "/" + sourceId));
        if (recoveryState(payout)) return toResponse(payout);
        if (payout.getStatus() == SellerPayoutStatus.RELEASED) {
            throw new IllegalArgumentException("Released payout cannot be disputed: " + payout.getPayoutId());
        }
        payout.setStatus(SellerPayoutStatus.DISPUTED);
        return toResponse(sellerPayoutRepository.save(payout));
    }

    @Transactional
    public SellerPayoutResponse markCancelled(String sourceType, String sourceId) {
        SellerPayout payout = sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout source not found: " + sourceType + "/" + sourceId));
        if (recoveryState(payout)) return toResponse(payout);
        if (payout.getStatus() == SellerPayoutStatus.RELEASED) {
            throw new IllegalArgumentException("Released payout cannot be cancelled: " + payout.getPayoutId());
        }
        payout.setStatus(SellerPayoutStatus.CANCELLED);
        return toResponse(sellerPayoutRepository.save(payout));
    }

    @Transactional
    public Optional<SellerPayoutResponse> cancelForOrderCancellation(String sourceType, String sourceId) {
        return sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .map(payout -> {
                    if (recoveryState(payout)) return toResponse(payout);
                    payout.setStatus(payout.getStatus() == SellerPayoutStatus.RELEASED
                            ? SellerPayoutStatus.RECOVERY_REQUIRED
                            : SellerPayoutStatus.CANCELLED);
                    return toResponse(sellerPayoutRepository.save(payout));
                });
    }

    /** 입금이 취소되기 전에 이미 송금한 정산금은 회수 대상으로 표시한다. 송금 전이면 정산 가드가 막는다. */
    @Transactional
    public void holdForDepositReversal(String sourceType, String sourceId) {
        sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .filter(payout -> payout.getStatus() == SellerPayoutStatus.RELEASED)
                .ifPresent(payout -> {
                    payout.setStatus(SellerPayoutStatus.RECOVERY_REQUIRED);
                    sellerPayoutRepository.save(payout);
                });
    }

    /** 다시 입금됐으므로 송금한 정산금을 회수하지 않아도 된다. 다른 회수 사유가 없는지는 주문을 잠근 호출자가 확인한다. */
    @Transactional
    public void releaseDepositHold(String sourceType, String sourceId) {
        sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .filter(payout -> payout.getStatus() == SellerPayoutStatus.RECOVERY_REQUIRED && payout.getReleasedAt() != null)
                // 새 송금으로 대체한 이전 송금까지 나갔다면 두 번 보낸 것이라 입금과 관계없이 회수해야 한다.
                .filter(payout -> !sellerPayoutTransferRepository.existsByPayoutIdAndStatusAndSupersededAtIsNotNull(
                        payout.getPayoutId(), PayoutTransferStatus.SUCCEEDED))
                .ifPresent(payout -> {
                    payout.setStatus(SellerPayoutStatus.RELEASED);
                    sellerPayoutRepository.save(payout);
                });
    }

    @Transactional
    public void disputeUnlessSettled(String sourceType, String sourceId) {
        sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .filter(payout -> !recoveryState(payout) && payout.getStatus() != SellerPayoutStatus.RELEASED)
                .ifPresent(payout -> {
                    payout.setStatus(SellerPayoutStatus.DISPUTED);
                    sellerPayoutRepository.save(payout);
                });
    }

    @Transactional
    public Optional<SellerPayoutResponse> applyProviderRefundStatus(String sourceType, String sourceId, boolean partialRefund) {
        return sellerPayoutRepository.findBySourceForUpdate(sourceType, sourceId)
                .map(payout -> {
                    if (recoveryState(payout)) return toResponse(payout);
                    if (payout.getStatus() == SellerPayoutStatus.RELEASED) {
                        payout.setStatus(SellerPayoutStatus.RECOVERY_REQUIRED);
                    } else if (partialRefund) {
                        payout.setStatus(SellerPayoutStatus.DISPUTED);
                    } else {
                        payout.setStatus(SellerPayoutStatus.CANCELLED);
                    }
                    return toResponse(sellerPayoutRepository.save(payout));
                });
    }

    @Transactional
    public SellerPayoutResponse markRecovered(String payoutId) {
        SellerPayout payout = sellerPayoutRepository.findByPayoutIdForUpdate(payoutId)
                .orElseThrow(() -> new IllegalArgumentException("Seller payout not found: " + payoutId));
        if (payout.getStatus() == SellerPayoutStatus.RECOVERED) {
            return toResponse(payout);
        }
        if (payout.getStatus() != SellerPayoutStatus.RECOVERY_REQUIRED) {
            throw new IllegalArgumentException("Only recovery-required payouts can be marked recovered: " + payoutId);
        }
        payout.setStatus(SellerPayoutStatus.RECOVERED);
        return toResponse(sellerPayoutRepository.save(payout));
    }

    private boolean recoveryState(SellerPayout payout) {
        return payout.getStatus() == SellerPayoutStatus.RECOVERY_REQUIRED
                || payout.getStatus() == SellerPayoutStatus.RECOVERED;
    }

    private SellerPayoutResponse toResponse(SellerPayout payout) {
        SellerPayoutTransfer transfer = sellerPayoutTransferRepository != null
                ? sellerPayoutTransferRepository.findCurrentByPayoutId(payout.getPayoutId()).orElse(null)
                : null;
        return toResponse(payout, transfer);
    }

    private SellerPayoutResponse toResponse(SellerPayout payout, SellerPayoutTransfer transfer) {
        return SellerPayoutResponse.builder()
                .payoutId(payout.getPayoutId())
                .sellerId(payout.getSellerId())
                .sourceType(payout.getSourceType())
                .sourceId(payout.getSourceId())
                .paymentMethod(payout.getPaymentMethod())
                .grossAmount(payout.getGrossAmount())
                .pgFee(orZero(payout.getPgFee()))
                .pgFeeRate(orZero(payout.getPgFeeRate()))
                .platformFee(payout.getPlatformFee())
                .platformFeeRate(payout.getPlatformFeeRate() != null ? payout.getPlatformFeeRate() : PLATFORM_FEE_RATE)
                .feeVat(orZero(payout.getFeeVat()))
                .netAmount(payout.getNetAmount())
                .feePolicyVersion(payout.getFeePolicyVersion())
                .scheduleType(payout.getScheduleType())
                .scheduledPayoutDate(payout.getScheduledPayoutDate())
                .statementId(payout.getStatementId())
                .status(payout.getStatus())
                .transferStatus(transfer != null ? transfer.getStatus() : null)
                .providerTransferId(transfer != null ? transfer.getProviderTransferId() : null)
                .providerStatus(transfer != null ? transfer.getProviderStatus() : null)
                .transferFailureReason(transfer != null ? transfer.getFailureReason() : null)
                .transferCompletedAt(transfer != null ? transfer.getCompletedAt() : null)
                .createdAt(payout.getCreatedAt())
                .releasedAt(payout.getReleasedAt())
                .build();
    }

    private Map<String, SellerPayoutTransfer> loadTransfersByPayout(List<SellerPayout> payouts) {
        if (sellerPayoutTransferRepository == null || payouts == null || payouts.isEmpty()) {
            return Map.of();
        }
        List<String> payoutIds = payouts.stream().map(SellerPayout::getPayoutId).toList();
        return sellerPayoutTransferRepository.findCurrentByPayoutIdIn(payoutIds).stream()
                .collect(Collectors.toMap(
                        SellerPayoutTransfer::getPayoutId,
                        t -> t,
                        (first, second) -> second
                ));
    }

    private BigDecimal orZero(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    private String shortId() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }
}
