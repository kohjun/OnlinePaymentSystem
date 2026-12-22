package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.model.marketplace.FulfillmentStatus;
import com.example.payment.domain.model.marketplace.MarketplaceOrder;
import com.example.payment.domain.model.marketplace.MarketplaceOrderStatus;
import com.example.payment.domain.model.marketplace.OrderCancellationStatus;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.MarketplaceOrderCancellationRepository;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.BankCodeRegistry;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 워크플로가 끝난 뒤 바뀐 가상계좌 입금 상태를 기록한다.
 *
 * 배송, 구매 확정, 정산 송금은 모두 마켓플레이스 주문을 잠근 채 결제 상태를 확인한다. 여기서도 주문, 결제 순으로
 * 잠가야 입금 취소와 발송이 서로를 못 본 채 함께 커밋되지 않는다.
 */
@Service
@RequiredArgsConstructor
public class VirtualAccountDepositWriter {

    private static final Set<String> APPROVED = Set.of("APPROVED", "COMPLETED");
    private static final int RECHECK_MINUTES = 10;
    private static final int LATE_REFUND_RETRY_MINUTES = 5;
    private static final String PAYOUT_SOURCE = "MARKETPLACE_ORDER";

    private final PaymentRecordRepository payments;
    private final MarketplaceOrderRepository orders;
    private final OrderRecordRepository coreOrders;
    private final InventoryReservationRecordRepository reservations;
    private final TossPaymentIntentRepository intents;
    private final MarketplaceOrderCancellationRepository cancellations;
    private final SellerPayoutService payouts;
    private final InventoryRestorationService inventory;
    private final MarketplaceNotificationService notifications;
    private final OutboxEventService outbox;
    private final VirtualAccountPolicy policy;

    /** 구매자가 입금 전에 취소를 요청했다고 적는다. 실제 취소는 토스에 확인한 뒤 워크플로가 끝낸다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean requestClose(String orderId) {
        String paymentId = payments.findByOrderId(orderId).map(PaymentRecord::getPaymentId).orElse(null);
        PaymentRecord payment = paymentId == null ? null : payments.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null || !"WAITING_FOR_DEPOSIT".equals(payment.getStatus()) || payment.getDepositReversedAt() != null) {
            return false;
        }
        if (payment.getDepositCloseReason() == null) {
            payment.setDepositCloseReason(VirtualAccountPolicy.BUYER_CANCELLED);
            payments.save(payment);
        }
        return true;
    }

    /** 입금이 확인된 가상계좌 결제. */
    @Transactional(readOnly = true)
    public Optional<PaymentRecord> findDeposited(String paymentId) {
        return payments.findById(paymentId)
                .filter(payment -> APPROVED.contains(payment.getStatus()))
                .filter(payment -> VirtualAccountPolicy.isVirtualAccount(payment.getMethod()));
    }

    /** 토스가 입금 완료를 입금 대기로 되돌렸다. 다시 입금될 때까지 배송과 정산을 멈춘다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reverse(String paymentId, PaymentGatewayResult observed) {
        MarketplaceOrder order = lockOrder(paymentId);
        PaymentRecord payment = payments.findByIdForUpdate(paymentId).orElseThrow();
        if (!APPROVED.contains(payment.getStatus()) || !matches(payment, observed)) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        payment.setStatus("WAITING_FOR_DEPOSIT");
        payment.setDepositReversedAt(now);
        payment.setVirtualAccountDueDate(observed.getVirtualAccountDueDate() != null
                ? observed.getVirtualAccountDueDate() : payment.getVirtualAccountDueDate());
        payment.setDepositRecheckAt(now.plusMinutes(RECHECK_MINUTES));
        payment.setFailureReason("DEPOSIT_REVERSED: 토스가 입금 완료를 취소했습니다. 다시 입금되어야 합니다.");
        payments.save(payment);
        record(payment, "PAYMENT_DEPOSIT_REVERSED");
        if (order != null) {
            payouts.holdForDepositReversal(PAYOUT_SOURCE, order.getMarketplaceOrderId());
            notifyBoth(order, "DEPOSIT_REVERSED", now,
                    "입금이 취소되었습니다", "의 입금이 취소되었습니다. "
                            + (payment.getVirtualAccountDueDate() == null || !payment.getVirtualAccountDueDate().isAfter(now) ? ""
                                    : MarketplaceNotificationService.displayTime(payment.getVirtualAccountDueDate()) + "까지 ")
                            + BankCodeRegistry.resolveBankName(payment.getVirtualAccountBank(), "발급된 은행") + " "
                            + payment.getVirtualAccountNumber() + " 계좌로 다시 입금해 주세요.",
                    "입금이 취소되어 배송을 보류합니다", "의 입금이 취소되었습니다. 다시 입금될 때까지 발송하지 마세요.");
        }
    }

    /** 취소됐던 입금이 다시 들어왔다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void restore(String paymentId, PaymentGatewayResult observed) {
        MarketplaceOrder order = lockOrder(paymentId);
        PaymentRecord payment = payments.findByIdForUpdate(paymentId).orElseThrow();
        if (!"WAITING_FOR_DEPOSIT".equals(payment.getStatus()) || payment.getDepositReversedAt() == null
                || !matches(payment, observed)) {
            return;
        }
        LocalDateTime reversedAt = payment.getDepositReversedAt();
        approve(payment, observed);
        payment.setDepositRecheckAt(LocalDateTime.now().plusMinutes(RECHECK_MINUTES));
        payments.save(payment);
        record(payment, "PAYMENT_DEPOSIT_RESTORED");
        if (order != null) {
            // 분쟁이나 주문 취소 때문에도 회수 대상이 된다. 그런 주문의 표시는 운영자가 확인하고 푼다.
            if (order.getDisputedAt() == null
                    && cancellations.findByMarketplaceOrderId(order.getMarketplaceOrderId()).isEmpty()) {
                payouts.releaseDepositHold(PAYOUT_SOURCE, order.getMarketplaceOrderId());
            }
            notifyBoth(order, "DEPOSIT_RESTORED", reversedAt,
                    "입금이 다시 확인되었습니다", "의 결제가 다시 완료되었습니다.",
                    "입금이 다시 확인되었습니다", "의 입금이 확인되어 발송할 수 있습니다.");
        }
    }

    /**
     * 취소된 입금이 기한까지 다시 들어오지 않았다. 받은 돈이 없으므로 환불하지 않고 주문을 끝낸다.
     *
     * @return 아직 끝낼 수 없어 나중에 다시 확인해야 하면 false
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean expireReversed(String paymentId, PaymentGatewayResult observed) {
        MarketplaceOrder order = lockOrder(paymentId);
        PaymentRecord payment = payments.findByIdForUpdate(paymentId).orElseThrow();
        LocalDateTime now = LocalDateTime.now();
        boolean cancelled = observed.observation() == PaymentGatewayResult.Observation.REFUNDED;
        if (!"WAITING_FOR_DEPOSIT".equals(payment.getStatus()) || payment.getDepositReversedAt() == null
                || !matches(payment, observed) || (!cancelled && !policy.isOverdue(payment, now))) {
            return false;
        }
        boolean paidOrder = coreOrders.findById(payment.getOrderId())
                .filter(core -> "PAID".equals(core.getStatus())).isPresent();
        if (order == null && paidOrder && intents.findByOrderId(payment.getOrderId())
                .filter(intent -> intent.getMarketplaceCheckoutType() != null).isPresent()) {
            // 결제가 끝났지만 마켓플레이스 주문이 아직 기록되지 않았다. 기록된 뒤에 그 주문을 함께 취소한다.
            return false;
        }
        payment.setStatus("FAILED");
        payment.setDepositCloseReason(VirtualAccountPolicy.REVERSED);
        payment.setDepositRecheckAt(cancelled ? null : now.plusHours(24));
        payment.setFailureReason(VirtualAccountPolicy.closedMessage(VirtualAccountPolicy.REVERSED));
        payments.save(payment);
        record(payment, "PAYMENT_FAILED");
        if (order == null) {
            // 결제를 마치지 못한 주문의 재고는 보상 중인 워크플로가 돌려놓는다.
            if (paidOrder) {
                setCoreStatus(payment.getOrderId(), "CANCELLED");
                inventory.restoreConfirmedReservation(payment.getReservationId(), "deposit-expired-" + paymentId);
            }
            return true;
        }
        if (order.getStatus() != MarketplaceOrderStatus.PAID) {
            return true;
        }
        if (order.getShippedAt() != null || order.getFulfillmentStatus() == FulfillmentStatus.SHIPPED) {
            // 이미 보낸 상품은 재고로 되돌릴 수 없다. 운영자가 회수하거나 정산을 취소하도록 분쟁으로 넘긴다.
            if (order.getDisputedAt() == null) {
                order.setDisputedAt(now);
                order.setDisputeReason("입금이 취소된 뒤 다시 입금되지 않았습니다. 운영자 확인이 필요합니다.");
                orders.save(order);
            }
            payouts.disputeUnlessSettled(PAYOUT_SOURCE, order.getMarketplaceOrderId());
        } else {
            order.setStatus(MarketplaceOrderStatus.CANCELLED);
            order.setFulfillmentStatus(FulfillmentStatus.CANCELLED);
            orders.save(order);
            setCoreStatus(order.getOrderId(), "CANCELLED");
            payouts.cancelForOrderCancellation(PAYOUT_SOURCE, order.getMarketplaceOrderId());
            inventory.restoreCancelledOrder(order, "order-cancel-restore-" + order.getMarketplaceOrderId());
            // 입금이 취소된 동안 접수된 주문 취소는 환불할 돈 없이 끝난다.
            cancellations.findByMarketplaceOrderId(order.getMarketplaceOrderId())
                    .filter(cancellation -> cancellation.getStatus() != OrderCancellationStatus.COMPLETED)
                    .ifPresent(cancellation -> {
                        cancellation.setStatus(OrderCancellationStatus.COMPLETED);
                        cancellation.setFailureReason(null);
                        cancellation.setCompletedAt(now);
                        cancellations.save(cancellation);
                    });
        }
        notifyBoth(order, "DEPOSIT_EXPIRED", payment.getDepositReversedAt(),
                "입금 기한이 지났습니다", "이 다시 입금되지 않아 취소되었습니다.",
                "입금되지 않은 주문이 있습니다", "이 다시 입금되지 않았습니다.");
        return true;
    }

    /** 실패로 끝낸 결제에 입금이 확인됐다. 이미 발송한 주문이면 정상 결제로 되살리고, 아니면 돌려준다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public LateDeposit recordLateDeposit(String paymentId, PaymentGatewayResult observed) {
        MarketplaceOrder order = lockOrder(paymentId);
        PaymentRecord payment = payments.findByIdForUpdate(paymentId).orElseThrow();
        if (!"FAILED".equals(payment.getStatus()) || !matches(payment, observed)
                // 아직 재고를 돌려놓는 중이다. 지금 승인으로 바꾸면 보상이 재고를 풀지 못한다.
                || reservations.findById(payment.getReservationId())
                        .filter(reservation -> "RESERVED".equals(reservation.getStatus())).isPresent()) {
            return LateDeposit.NOT_READY;
        }
        boolean shipped = order != null && order.getStatus() == MarketplaceOrderStatus.PAID;
        approve(payment, observed);
        payment.setDepositCloseReason(shipped ? null : VirtualAccountPolicy.LATE_DEPOSIT);
        payment.setDepositRecheckAt(LocalDateTime.now().plusMinutes(shipped ? RECHECK_MINUTES : LATE_REFUND_RETRY_MINUTES));
        payments.save(payment);
        record(payment, "PAYMENT_LATE_DEPOSIT");
        if (!shipped) {
            notifications.notifyCustomer(payment.getCustomerId(), "LATE_DEPOSIT_REFUND",
                    "취소된 주문에 입금되어 환불합니다",
                    "이미 취소된 주문의 가상계좌로 입금된 " + payment.getAmount().toBigInteger() + "원을 등록한 환불 계좌로 돌려드립니다.",
                    "PAYMENT", paymentId, "payment:" + paymentId + ":late-deposit");
        }
        return shipped ? LateDeposit.ORDER_RESTORED : LateDeposit.REFUND_REQUIRED;
    }

    public enum LateDeposit { NOT_READY, REFUND_REQUIRED, ORDER_RESTORED }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void scheduleRecheck(String paymentId, LocalDateTime at) {
        payments.findByIdForUpdate(paymentId).ifPresent(payment -> {
            payment.setDepositRecheckAt(at);
            payments.save(payment);
        });
    }

    private void approve(PaymentRecord payment, PaymentGatewayResult observed) {
        payment.setStatus("APPROVED");
        payment.setApprovalNumber(observed.getApprovalNumber());
        payment.setProcessedAt(LocalDateTime.now());
        payment.setDepositReversedAt(null);
        payment.setDepositCloseReason(null);
        payment.setFailureReason(null);
    }

    private MarketplaceOrder lockOrder(String paymentId) {
        return orders.findByPaymentId(paymentId)
                .map(order -> orders.findByIdForUpdate(order.getMarketplaceOrderId()).orElseThrow()).orElse(null);
    }

    private boolean matches(PaymentRecord payment, PaymentGatewayResult observed) {
        return Objects.equals(payment.getTransactionId(), observed.getTransactionId())
                && Objects.equals(payment.getOrderId(), observed.getOrderId())
                && Objects.equals(payment.getCurrency(), observed.getCurrency())
                && observed.getProcessedAmount() != null
                && payment.getAmount().compareTo(observed.getProcessedAmount()) == 0;
    }

    private void setCoreStatus(String orderId, String status) {
        coreOrders.findById(orderId).ifPresent(core -> {
            core.setStatus(status);
            coreOrders.save(core);
        });
    }

    private void record(PaymentRecord payment, String type) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("paymentId", payment.getPaymentId());
        payload.put("orderId", payment.getOrderId());
        payload.put("reservationId", payment.getReservationId());
        payload.put("status", payment.getStatus());
        outbox.record("PAYMENT", payment.getPaymentId(), type, "payment-events", payment.getPaymentId(), payload);
    }

    private void notifyBoth(MarketplaceOrder order, String type, LocalDateTime reversedAt,
                            String buyerTitle, String buyerMessage, String sellerTitle, String sellerMessage) {
        String orderId = order.getMarketplaceOrderId();
        // 같은 주문에서 입금 취소가 여러 번 일어날 수 있어 취소된 시각까지 넣어야 알림이 빠지지 않는다.
        String key = "order:" + orderId + ":" + type + ":" + reversedAt;
        notifications.notifyCustomer(order.getCustomerId(), type, buyerTitle, "주문 " + orderId + buyerMessage,
                PAYOUT_SOURCE, orderId, key + ":buyer");
        notifications.notifySeller(order.getSellerId(), type, sellerTitle, "주문 " + orderId + sellerMessage,
                PAYOUT_SOURCE, orderId, key + ":seller");
    }
}
