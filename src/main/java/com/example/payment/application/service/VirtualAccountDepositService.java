package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.application.dto.PaymentRefundRequest;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.service.PaymentGatewayService;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/**
 * 가상계좌를 닫고, 워크플로가 끝난 결제의 입금 상태가 바뀌면 반영한다.
 *
 * 토스는 입금 기한이 지난 계좌를 WAITING_FOR_DEPOSIT로 두고 웹훅도 보내지 않으므로, 시간이 지났을 때 직접 조회한다.
 * 상태는 언제나 토스에 조회한 결과로만 정한다. 조회하지 못하면 아무것도 바꾸지 않고 다시 시도한다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class VirtualAccountDepositService {

    private static final Set<String> APPROVED = Set.of("APPROVED", "COMPLETED");
    private static final int RETRY_MINUTES = 5;
    private static final int REVERSED_RECHECK_MINUTES = 10;

    private final PaymentRecordRepository payments;
    private final PaymentGatewayFactory gateways;
    private final VirtualAccountDepositWriter writer;
    private final RefundCoordinator refunds;
    private final VirtualAccountPolicy policy;

    /**
     * 입금 전인 계좌를 취소하고, 토스에 다시 조회한 결과를 돌려준다. 취소 응답은 근거로 쓰지 않는다.
     *
     * 환불 계좌를 일부러 보내지 않는다. 그 사이 입금됐다면 토스가 취소를 거절하므로, 받은 돈을 모르고 돌려보내거나
     * 결제한 구매자의 재고를 푸는 일이 없다. 돈이 움직이지 않는 요청이라 실패하면 새 키로 다시 보내도 된다.
     */
    public PaymentGatewayResult closeAccount(PaymentRecord payment) {
        PaymentGatewayService gateway = gateways.getGateway(payment.getMethod());
        String attempt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmm"));
        try {
            gateway.refund(PaymentRefundRequest.builder()
                    .transactionId(payment.getTransactionId())
                    .idempotencyKey("va-close-" + payment.getPaymentId() + "-" + attempt)
                    .currency(payment.getCurrency())
                    .reason("Virtual account closed: " + payment.getDepositCloseReason())
                    .build());
        } catch (RuntimeException unavailable) {
            log.warn("Virtual account cancellation unavailable: paymentId={}", payment.getPaymentId());
        }
        return lookup(gateway, payment);
    }

    /**
     * 웹훅을 받아 조회한 결과를 반영한다.
     *
     * @return 워크플로가 이미 끝난 결제라 여기서 반영했거나 바뀐 것이 없으면 true.
     *         false이면 아직 진행 중인 결제이므로 워크플로가 다시 조회해야 한다.
     */
    public boolean apply(PaymentGatewayResult observed) {
        return payments.findByTransactionId(observed.getTransactionId())
                .map(payment -> apply(payment, observed)).orElse(false);
    }

    /** 다시 조회할 시각이 된 결제를 확인한다. */
    public int recheckDue() {
        List<PaymentRecord> due = payments.findByDepositRecheckAtLessThanEqualOrderByDepositRecheckAtAsc(
                LocalDateTime.now(), PageRequest.of(0, 50));
        for (PaymentRecord payment : due) {
            try {
                PaymentGatewayResult observed = lookup(gateways.getGateway(payment.getMethod()), payment);
                if (observed.observation() == PaymentGatewayResult.Observation.UNKNOWN) {
                    retryLater(payment);
                } else {
                    apply(payment, observed);
                }
            } catch (RuntimeException failure) {
                log.warn("Virtual account recheck deferred: paymentId={}", payment.getPaymentId(), failure);
                retryLater(payment);
            }
        }
        return due.size();
    }

    private boolean apply(PaymentRecord payment, PaymentGatewayResult observed) {
        String paymentId = payment.getPaymentId();
        boolean waiting = observed.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT;
        boolean deposited = observed.observation() == PaymentGatewayResult.Observation.APPROVED && observed.usesVirtualAccount();
        boolean approved = APPROVED.contains(payment.getStatus());

        if ("FAILED".equals(payment.getStatus()) && deposited) {
            return switch (writer.recordLateDeposit(paymentId, observed)) {
                case REFUND_REQUIRED -> {
                    refundLateDeposit(paymentId);
                    yield true;
                }
                case ORDER_RESTORED -> true;
                case NOT_READY -> {
                    retryLater(payment);
                    yield false;
                }
            };
        }
        if (approved && deposited && VirtualAccountPolicy.LATE_DEPOSIT.equals(payment.getDepositCloseReason())) {
            refundLateDeposit(paymentId);
            return true;
        }
        if (approved && (waiting || observed.cancelledBeforeDeposit())) {
            writer.reverse(paymentId, observed);
            payments.findById(paymentId).ifPresent(reversed -> settleReversed(reversed, observed));
            return true;
        }
        if ("WAITING_FOR_DEPOSIT".equals(payment.getStatus()) && payment.getDepositReversedAt() != null) {
            settleReversed(payment, observed);
            return true;
        }
        if (payment.getDepositRecheckAt() != null && !payment.getDepositRecheckAt().isAfter(LocalDateTime.now())) {
            writer.scheduleRecheck(paymentId, null);
        }
        return waiting && "WAITING_FOR_DEPOSIT".equals(payment.getStatus());
    }

    private void settleReversed(PaymentRecord payment, PaymentGatewayResult observed) {
        LocalDateTime now = LocalDateTime.now();
        PaymentGatewayResult latest = observed;
        if (observed.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT && policy.isOverdue(payment, now)) {
            latest = closeAccount(payment);
        }
        boolean ended = latest.observation() == PaymentGatewayResult.Observation.REFUNDED
                || (latest.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT && policy.isOverdue(payment, now));
        if (latest.observation() == PaymentGatewayResult.Observation.APPROVED) {
            writer.restore(payment.getPaymentId(), latest);
        } else if (ended && !writer.expireReversed(payment.getPaymentId(), latest)) {
            retryLater(payment);
        } else if (!ended && latest.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT) {
            LocalDateTime next = now.plusMinutes(REVERSED_RECHECK_MINUTES);
            LocalDateTime deadline = policy.deadline(payment);
            // 기한 직후에 바로 다시 보도록 1초를 더한다.
            writer.scheduleRecheck(payment.getPaymentId(),
                    deadline != null && deadline.isBefore(next) ? deadline.plusSeconds(1) : next);
        } else if (!ended) {
            retryLater(payment);
        }
    }

    /** 환불 기록이 생기면 이후의 조회와 재시도는 RefundRecoveryService가 맡는다. */
    private void refundLateDeposit(String paymentId) {
        RefundCoordinator.RefundOutcome outcome = refunds.refund(
                paymentId, "late-deposit-" + paymentId, "Deposit arrived after the order was closed");
        writer.scheduleRecheck(paymentId, outcome.refund() != null ? null : LocalDateTime.now().plusMinutes(RETRY_MINUTES));
    }

    private void retryLater(PaymentRecord payment) {
        writer.scheduleRecheck(payment.getPaymentId(), LocalDateTime.now().plusMinutes(RETRY_MINUTES));
    }

    private PaymentGatewayResult lookup(PaymentGatewayService gateway, PaymentRecord payment) {
        try {
            PaymentGatewayResult observed = gateway.getPaymentStatus(payment.getTransactionId());
            return observed != null ? observed : PaymentGatewayResult.unknown("Empty provider response");
        } catch (RuntimeException unavailable) {
            return PaymentGatewayResult.unknown("Provider status lookup unavailable");
        }
    }
}
