package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class SellerPayoutTransferCoordinator {

    private final SellerPayoutTransferRepository transferRepository;
    private final ObjectProvider<SellerPayoutTransferGateway> gatewayProvider;
    private final PayoutTransferClaimWriter writer;

    public SellerPayoutTransfer transfer(SellerPayout payout) {
        SellerPayoutTransferGateway gateway = requireGateway();
        String gatewayName = gateway.providerName();
        if (gatewayName == null || gatewayName.isBlank()) {
            throw new IllegalStateException("Seller payout transfer gateway provider name is missing.");
        }
        var claim = writer.claim(payout.getPayoutId(), gatewayName, gateway.requiresRegisteredSeller());
        SellerPayoutTransfer transfer = claim.transfer();

        if (transfer.getStatus() == PayoutTransferStatus.SUCCEEDED) {
            return transfer;
        }
        requireSameProvider(transfer, gatewayName);
        if (claim.submit()) {
            return submit(gateway, payout, claim);
        }
        if (transfer.getStatus() == PayoutTransferStatus.FAILED) {
            // 거절된 송금은 원인을 고쳐야 통과한다. 자동으로 다시 보내지 않고 운영자의 재송금을 기다린다.
            throw resendRequired(transfer);
        }
        return requireAccepted(writer.observe(transfer.getTransferId(), lookup(gateway, transfer)));
    }

    /**
     * 거절이 확인된 송금을 운영자의 판단으로 다시 보낸다. 장부의 거절 기록만 믿지 않고 제공자에게 먼저
     * 조회하며, 이전 송금이 나가지 않았다는 확인을 얻지 못하면 보내지 않는다.
     */
    public SellerPayoutTransfer resendRejected(SellerPayout payout, String operatorId, String note) {
        SellerPayoutTransferGateway gateway = requireGateway();
        SellerPayoutTransfer rejected = transferRepository.findCurrentByPayoutId(payout.getPayoutId())
                .orElseThrow(() -> new IllegalArgumentException("Payout has no transfer to resend: " + payout.getPayoutId()));
        requireSameProvider(rejected, gateway.providerName());
        if (rejected.getStatus() != PayoutTransferStatus.FAILED) {
            throw new PayoutTransferBlockedException("PAYOUT_RESEND_NOT_ALLOWED",
                    "거절이 확인된 송금만 다시 보낼 수 있습니다. 현재 송금 상태: " + rejected.getStatus());
        }
        requireStillRejected(gateway, rejected);
        var claim = writer.claimResend(rejected.getTransferId(), gateway.providerName(),
                gateway.requiresRegisteredSeller(), operatorId, note);
        return submit(gateway, payout, claim);
    }

    private void requireStillRejected(SellerPayoutTransferGateway gateway, SellerPayoutTransfer rejected) {
        SellerPayoutTransferGateway.TransferResult checked = lookup(gateway, rejected);
        if (rejected.getProviderTransferId() == null
                && checked.proof() == SellerPayoutTransferGateway.Proof.ABSENT) {
            return;
        }
        if (checked.status() != PayoutTransferStatus.UNKNOWN) {
            // 거절로 알고 있던 송금의 다른 상태가 확인되면 장부부터 바로잡는다.
            writer.observe(rejected.getTransferId(), checked);
        }
        if (checked.status() != PayoutTransferStatus.FAILED
                || !PayoutTransferClaimWriter.receiptMatches(rejected, checked)) {
            throw new PayoutTransferBlockedException("PAYOUT_RESEND_NOT_CONFIRMED",
                    "이전 송금이 나가지 않았다는 것을 지급대행에서 확인하지 못해 다시 보내지 않았습니다: "
                            + rejected.getPayoutId());
        }
    }

    private SellerPayoutTransfer submit(SellerPayoutTransferGateway gateway, SellerPayout payout,
                                        PayoutTransferClaimWriter.Claim claim) {
        SellerPayoutTransfer transfer = claim.transfer();
        SellerPayoutTransferGateway.TransferResult result;
        try {
            result = gateway.transfer(new SellerPayoutTransferGateway.TransferRequest(
                    transfer.getPayoutId(),
                    payout.getSellerId(),
                    claim.accountRef(),
                    transfer.getDestinationSellerId(),
                    transfer.getScheduleType().name(),
                    transfer.getPayoutDate(),
                    transfer.getTransactionDescription(),
                    transfer.getAmount(),
                    transfer.getCurrency(),
                    transfer.getIdempotencyKey()
            ));
        } catch (RuntimeException e) {
            writer.observe(transfer.getTransferId(), SellerPayoutTransferGateway.TransferResult.unknown("Payout response unavailable"));
            throw new IllegalStateException("Payout transfer result is unknown: " + payout.getPayoutId(), e);
        }
        return requireAccepted(writer.observe(transfer.getTransferId(), result));
    }

    /** 결과가 확정되지 않은 송금을 제공자에게 조회만 한다. 어떤 답을 받아도 새로 보내지 않는다. */
    public SellerPayoutTransfer recheck(String transferId) {
        SellerPayoutTransfer transfer = transferRepository.findById(transferId)
                .orElseThrow(() -> new IllegalArgumentException("Payout transfer not found: " + transferId));
        if (transfer.getStatus() == PayoutTransferStatus.SUCCEEDED || transfer.getStatus() == PayoutTransferStatus.FAILED) {
            return transfer;
        }
        SellerPayoutTransferGateway gateway = requireGateway();
        requireSameProvider(transfer, gateway.providerName());
        return writer.observe(transferId, lookup(gateway, transfer));
    }

    public int reconcileStaleTransfers(Duration staleAfter, int batchSize) {
        if (staleAfter == null || staleAfter.isNegative() || staleAfter.isZero()) {
            throw new IllegalArgumentException("staleAfter must be positive.");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }

        SellerPayoutTransferGateway gateway = requireGateway();
        LocalDateTime updatedBefore = LocalDateTime.now().minus(staleAfter);
        List<SellerPayoutTransfer> staleTransfers = transferRepository
                .findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                        Set.of(PayoutTransferStatus.PROCESSING, PayoutTransferStatus.UNKNOWN),
                        updatedBefore,
                        PageRequest.of(0, batchSize));

        int reconciled = 0;
        for (SellerPayoutTransfer transfer : staleTransfers) {
            if (!sameProvider(transfer, gateway.providerName())) {
                writer.observe(transfer.getTransferId(), SellerPayoutTransferGateway.TransferResult.unknown("Payout provider mismatch"));
                continue;
            }

            try {
                writer.observe(transfer.getTransferId(), gateway.getStatus(
                        transfer.getProviderTransferId(), transfer.getIdempotencyKey(), transfer.lookupDate()));
                reconciled++;
            } catch (RuntimeException exception) {
                writer.observe(transfer.getTransferId(), SellerPayoutTransferGateway.TransferResult.unknown("Payout lookup unavailable"));
            }
        }
        return reconciled;
    }

    private SellerPayoutTransferGateway.TransferResult lookup(SellerPayoutTransferGateway gateway,
                                                              SellerPayoutTransfer transfer) {
        try {
            var result = gateway.getStatus(
                    transfer.getProviderTransferId(), transfer.getIdempotencyKey(), transfer.lookupDate());
            if (result != null && result.status() != null) {
                return result;
            }
        } catch (RuntimeException ignored) {
            // 조회 실패는 송금 실패의 근거가 아니다.
        }
        return SellerPayoutTransferGateway.TransferResult.unknown("Payout lookup unavailable");
    }

    private SellerPayoutTransfer requireAccepted(SellerPayoutTransfer saved) {
        if (saved.getStatus() == PayoutTransferStatus.FAILED) {
            throw resendRequired(saved);
        }
        if (saved.getStatus() != PayoutTransferStatus.SUCCEEDED
                && saved.getStatus() != PayoutTransferStatus.PROCESSING) {
            throw new IllegalStateException("Payout transfer did not succeed: " + saved.getStatus());
        }
        return saved;
    }

    private PayoutTransferBlockedException resendRequired(SellerPayoutTransfer transfer) {
        return new PayoutTransferBlockedException("PAYOUT_RESEND_REQUIRED",
                "지급대행이 송금을 거절했습니다. 운영자가 원인을 확인하고 다시 보내야 합니다: "
                        + (transfer.getFailureReason() != null ? transfer.getFailureReason() : transfer.getPayoutId()));
    }

    private SellerPayoutTransferGateway requireGateway() {
        SellerPayoutTransferGateway gateway = gatewayProvider.getIfAvailable();
        if (gateway == null) {
            throw new IllegalStateException("Seller payout transfer gateway is not configured.");
        }
        return gateway;
    }

    private void requireSameProvider(SellerPayoutTransfer transfer, String gatewayName) {
        if (!sameProvider(transfer, gatewayName)) {
            throw new IllegalStateException("Configured payout provider does not match the existing transfer provider.");
        }
    }

    private static boolean sameProvider(SellerPayoutTransfer transfer, String gatewayName) {
        return gatewayName != null && gatewayName.equalsIgnoreCase(transfer.getProvider());
    }
}
