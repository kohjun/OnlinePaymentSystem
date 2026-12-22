package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.*;
import com.example.payment.domain.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PayoutTransferClaimWriter {
    private final SellerPayoutRepository payouts;
    private final SellerPayoutTransferRepository transfers;
    private final MarketplaceOrderRepository orders;
    private final CommerceSettlementGuard guard;
    private final SellerPayoutAccountRepository accounts;
    private final PayoutSubmissionPolicy policy;

    /** 정산 건의 첫 송금을 선점한다. 이미 송금 기록이 있으면 결과와 관계없이 다시 보내지 않는다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(String payoutId, String provider, boolean requiresRegisteredSeller) {
        var recorded = transfers.findCurrentByPayoutId(payoutId).orElse(null);
        if (recorded != null) return Claim.existing(recorded);
        var locked = lockForSubmission(payoutId);
        var existing = transfers.findCurrentByPayoutId(payoutId).orElse(null);
        if (existing != null) return Claim.existing(existing);
        return submit(locked, provider, requiresRegisteredSeller, "seller-payout:" + payoutId, 1);
    }

    /**
     * 거절이 확인된 송금을 새 송금으로 대체한다. 토스는 refPayoutId를 다시 받지 않으므로 키도 새로 만든다.
     * 호출하기 전에 이전 송금이 나가지 않았다는 것을 제공자에게 다시 확인해야 한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claimResend(String rejectedTransferId, String provider, boolean requiresRegisteredSeller,
                             String operatorId, String note) {
        String payoutId = transfers.findPayoutId(rejectedTransferId).orElseThrow();
        var locked = lockForSubmission(payoutId);
        var rejected = transfers.findById(rejectedTransferId).orElseThrow();
        if (rejected.getSupersededAt() != null || transfers.existsByPayoutIdAndStatusNot(payoutId, PayoutTransferStatus.FAILED)) {
            throw new PayoutTransferBlockedException("PAYOUT_RESEND_NOT_ALLOWED",
                    "그사이 송금 상태가 바뀌어 다시 보내지 않았습니다: " + payoutId);
        }
        int attempt = rejected.getAttemptCount() + 1;
        // 부분 유니크 인덱스가 현재 송금을 하나로 제한하므로 이전 행을 먼저 반영한다.
        rejected.setSupersededAt(LocalDateTime.now());
        rejected.setResentBy(operatorId);
        rejected.setResendNote(note);
        transfers.saveAndFlush(rejected);
        return submit(locked, provider, requiresRegisteredSeller, "seller-payout:" + payoutId + ":r" + attempt, attempt);
    }

    // 계좌를 가장 먼저 잠가 송금 직전의 계좌 변경과 같은 셀러의 한도 계산을 한 줄로 세운다. 이어서 주문, 정산 순서다.
    private Locked lockForSubmission(String payoutId) {
        var account = payouts.findSellerId(payoutId).flatMap(accounts::findBySellerIdForUpdate).orElse(null);
        var order = lockOrder(payoutId);
        var payout = payouts.findByPayoutIdForUpdate(payoutId).orElseThrow();
        return new Locked(account, order, payout);
    }

    private MarketplaceOrder lockOrder(String payoutId) {
        return payouts.findMarketplaceOrderId(payoutId)
                .map(id -> orders.findByIdForUpdate(id).orElseThrow()).orElse(null);
    }

    private Claim submit(Locked locked, String provider, boolean requiresRegisteredSeller, String key, int attempt) {
        var payout = locked.payout();
        if (locked.order() != null) guard.requireClear(locked.order());
        if (payout.getStatus() != SellerPayoutStatus.READY_FOR_RELEASE) {
            throw new PayoutTransferBlockedException("PAYOUT_NOT_READY",
                    "Payout is not ready for release: " + payout.getPayoutId());
        }
        var submission = policy.prepare(payout, locked.account(), requiresRegisteredSeller,
                since -> transfers.sumCommittedToSeller(payout.getSellerId(), since,
                        since.atStartOfDay(PayoutBusinessCalendar.ZONE)
                                .withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()),
                ZonedDateTime.now());
        LocalDateTime now = LocalDateTime.now();
        var transfer = transfers.saveAndFlush(SellerPayoutTransfer.builder()
                .transferId("PTR-" + UUID.randomUUID()).payoutId(payout.getPayoutId()).idempotencyKey(key)
                .amount(payout.getNetAmount()).currency("KRW").provider(provider)
                .destinationSellerId(submission.destinationSellerId())
                .scheduleType(submission.scheduleType())
                .payoutDate(submission.payoutDate())
                .transactionDescription(PayoutSubmissionPolicy.TRANSACTION_DESCRIPTION)
                .providerStatus("REQUESTED")
                .status(PayoutTransferStatus.PROCESSING).attemptCount(attempt)
                .lastCheckedAt(now).createdAt(now).updatedAt(now).build());
        return new Claim(transfer, true, locked.account().getAccountRef());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public SellerPayoutTransfer observe(String transferId, SellerPayoutTransferGateway.TransferResult result) {
        String payoutId = transfers.findPayoutId(transferId).orElseThrow();
        var order = lockOrder(payoutId);
        var payout = payouts.findByPayoutIdForUpdate(payoutId).orElseThrow();
        var transfer = transfers.findById(transferId).orElseThrow();
        if (transfer.getStatus() == PayoutTransferStatus.SUCCEEDED) return transfer;
        if (!verifiable(transfer, result)) {
            result = SellerPayoutTransferGateway.TransferResult.unknown("PAYOUT_RESPONSE_MISMATCH");
        }
        // 확인된 거절은 조회 실패로 되돌리지 않는다. 제공자의 영수증만 이 상태를 바꿀 수 있다.
        if (transfer.getStatus() == PayoutTransferStatus.FAILED && result.status() == PayoutTransferStatus.UNKNOWN) {
            return transfer;
        }
        transfer.setStatus(result.status());
        transfer.setLastCheckedAt(LocalDateTime.now());
        if (result.providerTransferId() != null) transfer.setProviderTransferId(result.providerTransferId());
        transfer.setFailureReason(result.failureReason());
        if (result.status() == PayoutTransferStatus.SUCCEEDED) {
            transfer.setProviderStatus("COMPLETED");
            transfer.setRawReceiptRef(result.providerTransferId());
            transfer.setCompletedAt(LocalDateTime.now());
            // 이미 새 송금으로 대체된 송금이 뒤늦게 성공하면 두 번 나갔을 수 있어 운영자가 확인해야 한다.
            boolean clear = payout.getStatus() == SellerPayoutStatus.READY_FOR_RELEASE
                    && transfer.getSupersededAt() == null;
            if (order != null) {
                try { guard.requireClear(order); }
                catch (IllegalStateException blocked) { clear = false; }
            }
            payout.setStatus(clear ? SellerPayoutStatus.RELEASED : SellerPayoutStatus.RECOVERY_REQUIRED);
            payout.setReleasedAt(LocalDateTime.now());
            payouts.save(payout);
        } else if (result.status() == PayoutTransferStatus.PROCESSING) {
            transfer.setProviderStatus("IN_PROGRESS");
        } else if (result.status() == PayoutTransferStatus.FAILED) {
            transfer.setProviderStatus(notCreated(result) ? "NOT_CREATED" : "FAILED");
        } else {
            transfer.setProviderStatus("UNKNOWN");
        }
        return transfers.saveAndFlush(transfer);
    }

    /**
     * @param accountRef 오류 메시지에서 가릴 계좌 참조값. 새로 보내는 송금에만 있다.
     */
    public record Claim(SellerPayoutTransfer transfer, boolean submit, String accountRef) {
        static Claim existing(SellerPayoutTransfer transfer) {
            return new Claim(transfer, false, null);
        }
    }

    private record Locked(SellerPayoutAccount account, MarketplaceOrder order, SellerPayout payout) {}

    private static boolean notCreated(SellerPayoutTransferGateway.TransferResult result) {
        return result.proof() == SellerPayoutTransferGateway.Proof.NOT_CREATED;
    }

    private boolean verifiable(SellerPayoutTransfer transfer, SellerPayoutTransferGateway.TransferResult result) {
        if (result == null || result.status() == null) return false;
        if (notCreated(result)) {
            // 제공자 송금 ID가 이미 있으면 송금이 만들어진 것이므로 '만들어지지 않았다'는 답과 모순된다.
            return result.status() == PayoutTransferStatus.FAILED
                    && result.providerTransferId() == null && transfer.getProviderTransferId() == null
                    && transfer.getIdempotencyKey() != null
                    && transfer.getIdempotencyKey().equals(result.referenceKey());
        }
        if (result.providerTransferId() != null && transfer.getProviderTransferId() != null
                && !transfer.getProviderTransferId().equals(result.providerTransferId())) return false;
        // Transport errors may carry no receipt. They must not establish a new provider identity.
        if (result.status() == PayoutTransferStatus.UNKNOWN && result.referenceKey() == null) {
            return result.providerTransferId() == null
                    || result.providerTransferId().equals(transfer.getProviderTransferId());
        }
        return receiptMatches(transfer, result);
    }

    /** 영수증이 이 송금의 것인지. 참조 키·금액·통화가 모두 같고 제공자 송금 ID가 있어야 한다. */
    static boolean receiptMatches(SellerPayoutTransfer transfer, SellerPayoutTransferGateway.TransferResult result) {
        return result.providerTransferId() != null && !result.providerTransferId().isBlank()
                && (transfer.getProviderTransferId() == null
                        || transfer.getProviderTransferId().equals(result.providerTransferId()))
                && transfer.getIdempotencyKey() != null && transfer.getIdempotencyKey().equals(result.referenceKey())
                && transfer.getAmount() != null && result.amount() != null
                && transfer.getAmount().compareTo(result.amount()) == 0
                && transfer.getCurrency() != null && transfer.getCurrency().equals(result.currency());
    }
}
