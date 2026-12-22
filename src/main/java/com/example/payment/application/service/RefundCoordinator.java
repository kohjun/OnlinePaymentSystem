package com.example.payment.application.service;

import org.springframework.beans.factory.annotation.Autowired;
import com.example.payment.application.dto.RefundReceiveAccount;
import com.example.payment.application.dto.PaymentRefundResult;
import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.application.dto.PaymentRefundRequest;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.RefundRecord;
import com.example.payment.domain.exception.PaymentGatewayResultUnknownException;
import com.example.payment.domain.service.PaymentGatewayService;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class RefundCoordinator {

    private final PaymentGatewayFactory gatewayFactory;
    private final RefundLedgerWriter ledgerWriter;
    private RefundAccountService refundAccounts;
    private VirtualAccountDepositWriter deposits;
    private MarketplaceNotificationService notifications;

    @Autowired
    public void setVirtualAccountDependencies(RefundAccountService refundAccounts, VirtualAccountDepositWriter deposits,
                                              MarketplaceNotificationService notifications) {
        this.refundAccounts = refundAccounts;
        this.deposits = deposits;
        this.notifications = notifications;
    }

    public RefundOutcome refund(String paymentId, String idempotencyKey, String reason) {
        String effectiveKey = defaultText(idempotencyKey, "manual-" + paymentId);
        String refundId = "RF-" + paymentId + "-" + effectiveKey;
        String refundReason = defaultText(reason, "Manual refund request");

        recordUnnoticedReversal(paymentId);
        RefundLedgerWriter.BeginResult begin = ledgerWriter.begin(paymentId, effectiveKey, refundId);
        if (begin.refund() == null || "REFUND_ALREADY_SUCCEEDED".equals(begin.code())) {
            return new RefundOutcome("REFUND_ALREADY_SUCCEEDED".equals(begin.code()), begin.code(), begin.message(), begin.payment(), begin.refund());
        }
        PaymentRecord payment = begin.payment();
        RefundRecord refund = begin.refund();
        PaymentGatewayService gateway = gatewayFactory.getGateway(payment.getMethod());
        try {
            var observed = ledgerWriter.observe(paymentId, gateway.getPaymentStatus(payment.getTransactionId()), refund, begin.ready());
            if ("SUCCEEDED".equals(observed.refund().getStatus())) return outcome(observed);
            if (!begin.ready()) return outcome(observed);
            refund = observed.refund();
        } catch (Exception unavailable) {
            return outcome(ledgerWriter.unknown(paymentId, refund, "Provider refund lookup unavailable", refundReason));
        }

        RefundReceiveAccount account = null;
        if (VirtualAccountPolicy.isVirtualAccount(payment.getMethod()) && refundAccounts != null) {
            account = refundAccounts.find(payment).orElse(null);
            if (account == null) {
                return accountProblem(ledgerWriter.failed(paymentId, refund,
                        PaymentRefundResult.ACCOUNT_REQUIRED + ": 환불받을 계좌가 등록되지 않았습니다.", refundReason));
            }
        }
        com.example.payment.application.dto.PaymentRefundResult result;
        try {
            result = gateway.refund(PaymentRefundRequest.builder().transactionId(payment.getTransactionId())
                    .idempotencyKey(providerKey(refund)).amount(refund.getAmount())
                    .currency(refund.getCurrency()).reason(refundReason).refundReceiveAccount(account).build());
        } catch (Exception unavailable) {
            result = com.example.payment.application.dto.PaymentRefundResult.unknown("Provider refund result unavailable");
        }
        if (result == null || result.status() == com.example.payment.application.dto.PaymentRefundResult.Status.UNKNOWN) {
            return outcome(ledgerWriter.unknown(paymentId, refund, "Provider refund result unavailable", refundReason));
        }
        if (result.status() == com.example.payment.application.dto.PaymentRefundResult.Status.FAILED) {
            RefundLedgerWriter.ResultRecord failed = ledgerWriter.failed(paymentId, refund, result.message(), refundReason);
            return PaymentRefundResult.isAccountProblem(result.message()) ? accountProblem(failed) : outcome(failed);
        }
        // Let DB failures propagate. Retrying the coordinator will query, never resubmit, this operation.
        return outcome(ledgerWriter.observe(paymentId, result.payment(), refund, false));
    }

    /**
     * 입금이 취소된 것을 모른 채 환불을 시작하면 받지 않은 돈의 환불 기록이 남는다. 가상계좌는 먼저 조회해 둔다.
     * 조회하지 못하면 아래 환불 절차의 조회도 실패해 결과를 모르는 환불로 남는다.
     */
    private void recordUnnoticedReversal(String paymentId) {
        if (deposits == null) return;
        deposits.findDeposited(paymentId).ifPresent(payment -> {
            PaymentGatewayResult observed;
            try {
                observed = gatewayFactory.getGateway(payment.getMethod()).getPaymentStatus(payment.getTransactionId());
            } catch (RuntimeException unavailable) {
                return;
            }
            if (observed != null && (observed.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT
                    || observed.cancelledBeforeDeposit())) {
                deposits.reverse(paymentId, observed);
            }
        });
    }

    /** 같은 키에 다른 본문을 보내면 토스가 거절하므로, 계좌를 고쳐 다시 보낼 때는 시도 횟수를 붙인다. */
    private String providerKey(RefundRecord refund) {
        return refund.getAttemptCount() <= 1 ? refund.getIdempotencyKey()
                : refund.getIdempotencyKey() + "-refund-account-" + refund.getAttemptCount();
    }

    private RefundOutcome accountProblem(RefundLedgerWriter.ResultRecord record) {
        PaymentRecord payment = record.payment();
        notifications.notifyCustomer(payment.getCustomerId(), "REFUND_ACCOUNT_REQUIRED",
                "환불받을 계좌를 확인해 주세요",
                "주문 " + payment.getOrderId() + "의 환불 계좌를 확인하지 못해 환불이 멈췄습니다. 계좌를 다시 입력하면 이어서 환불합니다.",
                "REFUND_ACCOUNT", payment.getOrderId(),
                "payment:" + payment.getPaymentId() + ":refund-account:" + record.refund().getAttemptCount());
        return outcome(record);
    }

    private RefundOutcome outcome(RefundLedgerWriter.ResultRecord record) {
        boolean success = record.refund() != null && "SUCCEEDED".equals(record.refund().getStatus());
        String status = record.refund() == null ? "UNKNOWN" : record.refund().getStatus();
        return new RefundOutcome(success, "REFUND_" + status, success ? "Refund completed" : "Refund verification required",
                record.payment(), record.refund());
    }

    private String defaultText(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    public record RefundOutcome(boolean success, String code, String message,
                                PaymentRecord payment, RefundRecord refund) {
    }
}
