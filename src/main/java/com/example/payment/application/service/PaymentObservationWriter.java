package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.application.temporal.ReservationWorkflowCommand;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.BankCodeRegistry;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class PaymentObservationWriter {
    private final PaymentRecordRepository payments;
    private final InventoryReservationRecordRepository reservations;
    private final OutboxEventService outbox;
    private final ReservationAuthorizationFence authorizationFence;
    private TossPaymentIntentRepository intents;
    private MarketplaceNotificationService notifications;
    private VirtualAccountPolicy virtualAccounts = new VirtualAccountPolicy(new TossPaymentsProperties());
    /** 승인 직후 한 번 더 조회해, 입금이 취소됐다는 웹훅을 놓친 경우를 찾는다. */
    private static final int APPROVAL_RECHECK_MINUTES = 10;
    /** 기한이 지나 닫은 계좌에 입금이 늦게 반영됐는지 다시 조회할 시각. */
    private static final int EXPIRY_RECHECK_HOURS = 24;
    private static final Set<String> TERMINAL_INTENTS = Set.of("SUCCESS", "FAILED", "CANCELLED", "CANCELED");
    private static final Set<String> PROTECTED = Set.of("REFUNDED", "PARTIALLY_REFUNDED", "REFUND_UNKNOWN", "REFUND_FAILED");

    @Autowired
    public void setVirtualAccountDependencies(TossPaymentIntentRepository intents, VirtualAccountPolicy virtualAccounts,
                                              MarketplaceNotificationService notifications) {
        this.intents = intents;
        this.virtualAccounts = virtualAccounts;
        this.notifications = notifications;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim begin(ReservationWorkflowCommand command) {
        // The reservation exists before payment; locking it also serializes the first insert with expiry.
        var reservation = reservations.findByIdForUpdate(command.getReservationId()).orElseThrow();
        PaymentRecord existing = payments.findByIdForUpdate(command.getPaymentId()).orElse(null);
        if (existing != null) return new Claim(existing, false);
        if (!Set.of("RESERVED", "CONFIRMED").contains(reservation.getStatus())) {
            throw new IllegalStateException("Inventory hold is not active");
        }
        authorizationFence.start(reservation, command);
        PaymentRecord payment = payments.saveAndFlush(PaymentRecord.builder()
                .paymentId(command.getPaymentId()).orderId(command.getOrderId())
                .reservationId(command.getReservationId()).customerId(command.getCustomerId())
                .amount(command.getAmount()).currency(command.getCurrency()).method(command.getPaymentMethod())
                .status("PROCESSING").createdAt(LocalDateTime.now()).build());
        reservation.setPaymentId(payment.getPaymentId());
        reservations.save(reservation);
        return new Claim(payment, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentRecord apply(ReservationWorkflowCommand command, PaymentGatewayResult observation) {
        return record(command, observation, false);
    }

    /** 토스에 계좌 취소를 요청한 뒤 다시 조회한 결과를 적는다. 기한이 지난 계좌는 이때만 실패로 끝낼 수 있다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentRecord applyAfterClose(ReservationWorkflowCommand command, PaymentGatewayResult observation) {
        return record(command, observation, true);
    }

    private PaymentRecord record(ReservationWorkflowCommand command, PaymentGatewayResult observation, boolean closeAttempted) {
        PaymentGatewayResult result = observation == null ? PaymentGatewayResult.unknown("Empty provider response") : observation;
        // 발급된 계좌는 예약, 결제 의도, 결제에 함께 적는다. 다른 경로와 같은 순서로 잠근다.
        boolean issued = result.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT;
        InventoryReservationRecord hold = issued
                ? reservations.findByIdForUpdate(command.getReservationId()).orElse(null) : null;
        TossPaymentIntent intent = issued && intents != null && command.getTossIntentId() != null
                ? intents.findByIdForUpdate(command.getTossIntentId()).orElse(null) : null;

        PaymentRecord payment = payments.findByIdForUpdate(command.getPaymentId()).orElseThrow();
        if (PROTECTED.contains(payment.getStatus())) return payment;
        String previous = payment.getStatus();
        boolean mismatched = result.observation() != PaymentGatewayResult.Observation.UNKNOWN
                && (result.observation() != PaymentGatewayResult.Observation.REJECTED || result.getTransactionId() != null)
                && !matches(command, result);
        if (mismatched) {
            result = PaymentGatewayResult.unknown("PROVIDER_RESPONSE_MISMATCH: operator verification required");
        }
        String next = switch (result.observation()) {
            case APPROVED -> "APPROVED";
            case WAITING_FOR_DEPOSIT -> "WAITING_FOR_DEPOSIT";
            case REJECTED -> "FAILED";
            // Cancellation receipts are finalized by the refund writer, never by an approval observation.
            // An account cancelled before any deposit holds no money, so there is nothing to refund.
            case REFUNDED -> result.cancelledBeforeDeposit() ? "FAILED" : "UNKNOWN";
            case PARTIALLY_REFUNDED, UNKNOWN -> "UNKNOWN";
        };
        if (Set.of("APPROVED", "COMPLETED").contains(previous) && !"APPROVED".equals(next)) return payment;
        // 닫은 가상계좌는 다시 열지 않는다. 뒤늦은 입금은 VirtualAccountDepositService가 돌려준다.
        if ("FAILED".equals(previous) && payment.getVirtualAccountNumber() != null) return payment;
        // 조회가 잠깐 실패해도 발급된 계좌는 그대로다. 구매자가 계속 입금할 수 있게 둔다.
        if ("WAITING_FOR_DEPOSIT".equals(previous) && "UNKNOWN".equals(next) && !mismatched) return payment;

        String failureReason = "APPROVED".equals(next) ? null : result.getErrorMessage();
        if ("WAITING_FOR_DEPOSIT".equals(next)) {
            recordAccount(payment, result);
            if (payment.getDepositCloseReason() == null) {
                payment.setDepositCloseReason(virtualAccounts.rejectionOf(command.getPaymentMethod(), payment.getCreatedAt(), result));
            }
            boolean overdue = virtualAccounts.isOverdue(payment, LocalDateTime.now());
            if (overdue && payment.getDepositCloseReason() == null) {
                payment.setDepositCloseReason(VirtualAccountPolicy.EXPIRED);
            }
            if (overdue && closeAttempted) {
                next = "FAILED";
                payment.setDepositRecheckAt(LocalDateTime.now().plusHours(EXPIRY_RECHECK_HOURS));
            }
            if ("WAITING_FOR_DEPOSIT".equals(next)) {
                keepUntilDeposit(payment, hold, intent, command.getWorkflowId(), result.getDepositorName());
                if (intent != null && payment.getDepositCloseReason() == null && !"WAITING_FOR_DEPOSIT".equals(previous)) {
                    notifyIssued(payment, intent);
                }
            }
        }
        if ("FAILED".equals(next) && (payment.getDepositCloseReason() != null || result.cancelledBeforeDeposit())) {
            failureReason = VirtualAccountPolicy.closedMessage(payment.getDepositCloseReason());
        }
        if ("APPROVED".equals(next)) {
            payment.setDepositCloseReason(null);
            if (result.usesVirtualAccount()) {
                recordAccount(payment, result);
                payment.setDepositRecheckAt(LocalDateTime.now().plusMinutes(APPROVAL_RECHECK_MINUTES));
            }
            // 수수료와 환불 방식은 실제로 결제한 수단을 따른다.
            if (result.getPaymentMethod() != null
                    && result.usesVirtualAccount() != VirtualAccountPolicy.isVirtualAccount(payment.getMethod())) {
                payment.setMethod(result.getPaymentMethod());
            }
        }
        payment.setStatus(next);
        payment.setProcessedAt(LocalDateTime.now());
        payment.setFailureReason(failureReason);
        if ("APPROVED".equals(next) || result.observation() == PaymentGatewayResult.Observation.REFUNDED
                || result.observation() == PaymentGatewayResult.Observation.PARTIALLY_REFUNDED) {
            payment.setTransactionId(result.getTransactionId());
            payment.setApprovalNumber(result.getApprovalNumber());
            payment.setGatewayName(result.getGatewayName());
        }
        payments.saveAndFlush(payment);
        if (!Objects.equals(previous, next)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("workflowId", command.getWorkflowId());
            payload.put("correlationId", command.getCorrelationId());
            payload.put("reservationId", command.getReservationId());
            payload.put("paymentId", command.getPaymentId());
            payload.put("orderId", command.getOrderId());
            payload.put("status", next);
            outbox.record("PAYMENT", command.getPaymentId(), "APPROVED".equals(next) ? "PAYMENT_PROCESSED" : "PAYMENT_" + next,
                    "payment-events", command.getProductId(), payload);
        }
        return payment;
    }

    private void recordAccount(PaymentRecord payment, PaymentGatewayResult result) {
        payment.setTransactionId(result.getTransactionId());
        payment.setGatewayName(result.getGatewayName());
        payment.setVirtualAccountBank(result.getVirtualAccountBank());
        payment.setVirtualAccountNumber(result.getVirtualAccountNumber());
        payment.setVirtualAccountDueDate(result.getVirtualAccountDueDate());
    }

    /** 입금 기한까지 재고와 결제 의도를 붙잡아 두고, 받아들인 계좌만 구매자에게 보여 준다. */
    private void keepUntilDeposit(PaymentRecord payment, InventoryReservationRecord hold, TossPaymentIntent intent,
                                  String workflowId, String depositorName) {
        LocalDateTime deadline = virtualAccounts.deadline(payment);
        if (hold != null && deadline != null && "RESERVED".equals(hold.getStatus())
                && (hold.getExpiresAt() == null || deadline.isAfter(hold.getExpiresAt()))) {
            hold.setExpiresAt(deadline);
            reservations.save(hold);
        }
        if (intent == null || intent.getResponseBody() != null && TERMINAL_INTENTS.contains(intent.getStatus())) {
            return;
        }
        // 승인 응답을 돌려주기 전에 서버가 멈춰도 이 워크플로에서 이어서 처리하도록 함께 적는다.
        intent.setWorkflowId(workflowId);
        if (deadline != null) {
            intent.setExpiresAt(deadline);
        }
        if (payment.getDepositCloseReason() == null) {
            intent.setStatus(TossPaymentIntent.WAITING_FOR_DEPOSIT);
            intent.setResponseBody(null);
            intent.setVirtualAccountBank(payment.getVirtualAccountBank());
            intent.setVirtualAccountNumber(payment.getVirtualAccountNumber());
            intent.setVirtualAccountDueDate(payment.getVirtualAccountDueDate());
            intent.setDepositorName(depositorName);
        }
        intents.save(intent);
    }

    /** 결제 화면을 닫아도 계좌번호를 다시 찾고 취소할 수 있게 알림으로 남긴다. */
    private void notifyIssued(PaymentRecord payment, TossPaymentIntent intent) {
        notifications.notifyCustomer(payment.getCustomerId(), "VIRTUAL_ACCOUNT_ISSUED", "입금 계좌가 발급되었습니다",
                BankCodeRegistry.resolveBankName(payment.getVirtualAccountBank(), "발급된 은행") + " "
                        + payment.getVirtualAccountNumber() + " 계좌로 "
                        + MarketplaceNotificationService.displayTime(payment.getVirtualAccountDueDate()) + "까지 "
                        + payment.getAmount().toBigInteger() + "원을 입금해 주세요.",
                "TOSS_PAYMENT_INTENT", intent.getIntentId(), "payment:" + payment.getPaymentId() + ":account-issued");
    }

    private boolean matches(ReservationWorkflowCommand command, PaymentGatewayResult result) {
        if (result.getProcessedAmount() == null || result.getProcessedAmount().compareTo(command.getAmount()) != 0
                || !Objects.equals(result.getCurrency(), command.getCurrency())) return false;
        if (command.getTossPaymentKey() == null) return result.getTransactionId() != null;
        return Objects.equals(command.getTossPaymentKey(), result.getTransactionId())
                && Objects.equals(command.getTossOrderId(), result.getOrderId());
    }

    public record Claim(PaymentRecord payment, boolean authorize) {}
}
