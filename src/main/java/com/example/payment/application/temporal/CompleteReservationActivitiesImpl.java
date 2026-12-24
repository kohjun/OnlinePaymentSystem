package com.example.payment.application.temporal;

import com.example.payment.application.dto.PaymentGatewayRequest;
import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.application.service.InventorySyncIssueService;
import com.example.payment.application.service.RefundCoordinator;
import com.example.payment.application.service.VirtualAccountDepositService;
import com.example.payment.application.service.VirtualAccountPolicy;
import com.example.payment.application.service.booking.BookingPaymentWriter;
import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.OrderRecord;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.service.PaymentGatewayService;
import com.example.payment.infrastructure.gateway.PaymentGatewayFactory;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import io.temporal.activity.Activity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class CompleteReservationActivitiesImpl implements CompleteReservationActivities {

    private static final int RESERVATION_TTL_SECONDS = 300;

    private final ResourceReservationService resourceReservationService;
    private final InventoryRepository inventoryRepository;
    private final InventoryReservationRecordRepository reservationRepository;
    private final OrderRecordRepository orderRepository;
    private final PaymentRecordRepository paymentRepository;
    private final PaymentGatewayFactory paymentGatewayFactory;
    private final OutboxEventService outboxEventService;
    private final InventorySyncIssueService inventorySyncIssueService;
    private final RefundCoordinator refundCoordinator;
    private final com.example.payment.application.service.PaymentObservationWriter paymentWriter;
    private final com.example.payment.application.service.InventoryReleasePolicy releasePolicy;
    private final com.example.payment.application.service.RefundLedgerWriter refundWriter;
    private final com.example.payment.application.service.InventoryHoldService holds;
    private final BookingPaymentWriter bookings;
    private VirtualAccountDepositService deposits;
    private VirtualAccountPolicy virtualAccounts;

    @Autowired
    public void setVirtualAccountDependencies(VirtualAccountDepositService deposits, VirtualAccountPolicy virtualAccounts) {
        this.deposits = deposits;
        this.virtualAccounts = virtualAccounts;
    }

    @Override
    @Transactional
    public ReservationWorkflowStepResult reserveInventory(ReservationWorkflowCommand command) {
        InventoryReservationRecord existing = reservationRepository.findByIdForUpdate(command.getReservationId()).orElse(null);
        if (existing != null && ("RESERVED".equals(existing.getStatus()) || "CONFIRMED".equals(existing.getStatus()))) {
            if (!command.getProductId().equals(existing.getProductId())
                    || !command.getCustomerId().equals(existing.getCustomerId())
                    || !command.getQuantity().equals(existing.getQuantity())) {
                return ReservationWorkflowStepResult.failure("INVENTORY_HOLD_CONFLICT");
            }
            if ("RESERVED".equals(existing.getStatus())
                    && !existing.getExpiresAt().isAfter(LocalDateTime.now())
                    && (command.getTossIntentId() == null || !command.getTossIntentId().equals(existing.getClaimedIntentId()))) {
                return ReservationWorkflowStepResult.failure("INVENTORY_HOLD_EXPIRED");
            }
            claimSeat(existing, command);
            return ReservationWorkflowStepResult.builder()
                    .success(true)
                    .reservationId(existing.getReservationId())
                    .expiresAt(existing.getExpiresAt())
                    .status(existing.getStatus())
                    .message("reservation already exists")
                    .build();
        }

        // 아래에서 실패해도 Redis 선점은 풀지 않는다. 다음 시도가 같은 예약 번호의 선점을 이어 쓰므로,
        // 여기서 풀면 늦게 실행된 해제나 대사 작업이 재시도로 살아난 선점을 취소할 수 있다.
        // 모든 시도가 실패하면 워크플로가 부르는 cancelReservation이 되돌린다.
        boolean reserved = resourceReservationService.reserveResource(
                inventoryKey(command),
                command.getQuantity(),
                Duration.ofSeconds(RESERVATION_TTL_SECONDS),
                command.getReservationId()
        );

        if (!reserved) {
            // 실패를 반환하면 워크플로는 보상 없이 끝난다. 앞선 시도의 스크립트가 아직 실행되지 않았을 수 있다.
            if (Activity.getExecutionContext().getInfo().getAttempt() > 1) {
                resourceReservationService.releaseUncertainResource(
                        inventoryKey(command), command.getQuantity(), command.getReservationId());
            }
            return ReservationWorkflowStepResult.failure("재고 선점 실패: 재고가 부족합니다");
        }

        LocalDateTime expiresAt = LocalDateTime.now().plusSeconds(RESERVATION_TTL_SECONDS);
        InventoryReservationRecord record = reservationRepository.saveAndFlush(InventoryReservationRecord.builder()
                .reservationId(command.getReservationId())
                .productId(command.getProductId())
                .customerId(command.getCustomerId())
                .quantity(command.getQuantity())
                .seatId(command.getSeatId())
                // 승인 기록은 이 예약을 만든 결제 의도만 시작할 수 있다. 비워 두면 승인 요청이 나가지 못한다.
                .claimedIntentId(command.getTossIntentId())
                .status("RESERVED")
                .authorizationState("NOT_STARTED")
                .expiresAt(expiresAt)
                .createdAt(LocalDateTime.now())
                .build());

        Inventory inventory = inventoryRepository.findByIdForUpdate(command.getProductId())
                .orElseThrow(() -> new IllegalStateException(
                        "Inventory not found: " + command.getProductId()));
        if (inventory.getAvailableQuantity() < command.getQuantity()) {
            throw new IllegalStateException("Postgres inventory is lower than the Redis reservation result.");
        }
        inventory.setAvailableQuantity(inventory.getAvailableQuantity() - command.getQuantity());
        inventory.setReservedQuantity(inventory.getReservedQuantity() + command.getQuantity());
        inventoryRepository.saveAndFlush(inventory);

        outboxEventService.record("RESERVATION", command.getReservationId(), "RESERVATION_CREATED",
                "reservation-events", command.getProductId(), payload(command, "RESERVATION_CREATED"));

        return ReservationWorkflowStepResult.builder()
                .success(true)
                .reservationId(record.getReservationId())
                .expiresAt(record.getExpiresAt())
                .status(record.getStatus())
                .message("reservation created")
                .build();
    }

    @Override
    @Transactional
    public ReservationWorkflowStepResult createOrder(ReservationWorkflowCommand command) {
        var hold = reservationRepository.findByIdForUpdate(command.getReservationId()).orElseThrow();
        if (!java.util.Set.of("RESERVED", "CONFIRMED").contains(hold.getStatus())
                || "CLOSED_WITHOUT_AUTHORIZATION".equals(hold.getAuthorizationState())) {
            return ReservationWorkflowStepResult.failure("Inventory hold is no longer available for order creation");
        }
        OrderRecord existing = orderRepository.findById(command.getOrderId()).orElse(null);
        if (existing != null) {
            if ("CANCELLED".equals(existing.getStatus())) return ReservationWorkflowStepResult.failure("Order already cancelled");
            return ReservationWorkflowStepResult.builder()
                    .success(true)
                    .orderId(existing.getOrderId())
                    .status(existing.getStatus())
                    .message("order already exists")
                    .build();
        }

        if (!"RESERVED".equals(hold.getStatus())) return ReservationWorkflowStepResult.failure("Inventory is already confirmed");
        OrderRecord order = orderRepository.save(OrderRecord.builder()
                .orderId(command.getOrderId())
                .customerId(command.getCustomerId())
                .productId(command.getProductId())
                .reservationId(command.getReservationId())
                .quantity(command.getQuantity())
                .amount(command.getAmount())
                .unitPrice(command.getUnitPrice())
                .priceSource(command.getPriceSource())
                .priceCalculatedAt(command.getPriceCalculatedAt())
                .currency(command.getCurrency())
                .seatId(command.getSeatId())
                .status("CREATED")
                .createdAt(LocalDateTime.now())
                .build());

        reservationRepository.findById(command.getReservationId()).ifPresent(reservation -> {
            reservation.setOrderId(command.getOrderId());
            reservationRepository.save(reservation);
        });

        outboxEventService.record("ORDER", command.getOrderId(), "ORDER_CREATED",
                "order-events", command.getProductId(), payload(command, "ORDER_CREATED"));

        return ReservationWorkflowStepResult.builder()
                .success(true)
                .orderId(order.getOrderId())
                .status(order.getStatus())
                .message("order created")
                .build();
    }

    @Override
    public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
        var claim = paymentWriter.begin(command);
        if (!claim.authorize()) {
            if (isApprovedPayment(claim.payment().getStatus()) || "FAILED".equals(claim.payment().getStatus())) {
                return paymentResult(claim.payment(), isApprovedPayment(claim.payment().getStatus()), "existing payment");
            }
            return verifyPaymentStatus(command);
        }
        PaymentGatewayResult observation;
        try {
            observation = paymentGatewayFactory.getGateway(command.getPaymentMethod()).authorize(PaymentGatewayRequest.builder()
                    .paymentId(command.getPaymentId()).idempotencyKey(command.getPaymentId())
                    .customerId(command.getCustomerId()).amount(command.getAmount()).currency(command.getCurrency())
                    .method(command.getPaymentMethod()).tossPaymentKey(command.getTossPaymentKey())
                    .tossOrderId(command.getTossOrderId()).tossIntentId(command.getTossIntentId())
                    .orderName("EverySale").build());
        } catch (Exception failure) {
            observation = PaymentGatewayResult.unknown("Provider authorization result unavailable");
        }
        return recordObservation(command, observation);
    }

    /** Persistence errors must escape to Temporal; they are not evidence of provider rejection. */
    private ReservationWorkflowStepResult recordObservation(ReservationWorkflowCommand command,
                                                            PaymentGatewayResult observation) {
        PaymentRecord payment = paymentWriter.apply(command, observation);
        if (deposits != null && isClosing(payment)) {
            observation = deposits.closeAccount(payment);
            payment = paymentWriter.applyAfterClose(command, observation);
        }
        if (observation != null && (observation.observation() == PaymentGatewayResult.Observation.REFUNDED
                || observation.observation() == PaymentGatewayResult.Observation.PARTIALLY_REFUNDED)
                && !observation.cancelledBeforeDeposit()) {
            payment = refundWriter.observe(command.getPaymentId(), observation, null, false).payment();
        }
        return paymentResult(payment, isApprovedPayment(payment.getStatus()), payment.getFailureReason());
    }

    /** 받아들일 수 없거나 기한이 지났거나 구매자가 취소한 계좌. */
    private boolean isClosing(PaymentRecord payment) {
        return "WAITING_FOR_DEPOSIT".equals(payment.getStatus()) && payment.getDepositCloseReason() != null;
    }

    @Override
    @Transactional
    public ReservationWorkflowStepResult confirmInventory(ReservationWorkflowCommand command) {
        InventoryReservationRecord reservation = reservationRepository.findByIdForUpdate(command.getReservationId()).orElse(null);
        if (reservation == null) {
            return ReservationWorkflowStepResult.failure("예약 정보를 찾을 수 없어 확정 실패");
        }
        if ("CONFIRMED".equals(reservation.getStatus())) {
            return ReservationWorkflowStepResult.success("reservation already confirmed");
        }
        if (!"RESERVED".equals(reservation.getStatus())) {
            // 확정 전에 외부에서 환불돼 재고가 이미 넘어간 예약이다. Redis 반영이 늦으면 아래 확정은 통과해 버린다.
            return ReservationWorkflowStepResult.failure("이미 만료되거나 취소된 예약이라 확정 실패");
        }
        claimSeat(reservation, command);
        holds.applyPendingHandOver(reservation);

        boolean confirmed = resourceReservationService.confirmResource(
                inventoryKey(command),
                command.getQuantity(),
                command.getReservationId()
        );

        if (!confirmed) {
            return ReservationWorkflowStepResult.failure("Redis 예약 확정 실패");
        }

        try {
            reservation.setStatus("CONFIRMED");
            reservation.setOrderId(command.getOrderId());
            reservation.setPaymentId(command.getPaymentId());
            reservationRepository.saveAndFlush(reservation);

            Inventory inventory = inventoryRepository.findByIdForUpdate(command.getProductId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Inventory not found: " + command.getProductId()));
            inventory.setReservedQuantity(Math.max(0, inventory.getReservedQuantity() - command.getQuantity()));
            inventoryRepository.saveAndFlush(inventory);
        } catch (RuntimeException databaseFailure) {
            recordInventoryIssue(command, "CONFIRM_DB_APPLY_REQUIRED", databaseFailure);
            throw databaseFailure;
        }

        outboxEventService.record("RESERVATION", command.getReservationId(), "RESERVATION_CONFIRMED",
                "reservation-events", command.getProductId(), payload(command, "RESERVATION_CONFIRMED"));
        return ReservationWorkflowStepResult.success("inventory confirmed");
    }

    /**
     * 좌석 없이 저장된 이전 티켓 선점에 좌석을 묶는다. 이미 팔린 좌석이면 유일 인덱스가 거절하고,
     * 워크플로는 결제 전이면 선점을 취소하고 결제 뒤면 환불한다. 낙찰자 결제의 좌석 값은 검증된 적이 없어 쓰지 않는다.
     */
    private void claimSeat(InventoryReservationRecord reservation, ReservationWorkflowCommand command) {
        if (!"DIRECT_INTENT".equals(reservation.getOrigin()) || reservation.getActiveSeatId() != null
                || command.getSeatId() == null || command.getSeatId().isBlank()) return;
        reservation.setSeatId(command.getSeatId());
        reservation.setActiveSeatId(command.getSeatId());
        reservationRepository.saveAndFlush(reservation);
    }

    @Override
    @Transactional
    public ReservationWorkflowStepResult markOrderPaid(ReservationWorkflowCommand command) {
        OrderRecord order = orderRepository.findById(command.getOrderId()).orElse(null);
        if (order == null) {
            return ReservationWorkflowStepResult.failure("주문 정보를 찾을 수 없습니다");
        }
        if ("PAID".equals(order.getStatus())) {
            return ReservationWorkflowStepResult.success("order already paid");
        }

        bookings.confirm(command.getReservationId());
        order.setStatus("PAID");
        order.setPaymentId(command.getPaymentId());
        orderRepository.save(order);

        outboxEventService.record("ORDER", command.getOrderId(), "ORDER_PAID",
                "order-events", command.getProductId(), payload(command, "ORDER_PAID"));
        return ReservationWorkflowStepResult.success("order paid");
    }

    @Override
    @Transactional
    public void cancelReservation(ReservationWorkflowCommand command, String reason) {
        bookings.fail(command.getReservationId());
        if (!holds.compensate(command)) return;

        // A late createOrder retry may have committed between the two compensation activities.
        cancelOrderLocked(command, reason);

        outboxEventService.record("RESERVATION", command.getReservationId(), "RESERVATION_CANCELLED",
                "reservation-events", command.getProductId(), payload(command, "RESERVATION_CANCELLED", reason));
    }

    @Override
    @Transactional
    public void cancelOrder(ReservationWorkflowCommand command, String reason) {
        reservationRepository.findByIdForUpdate(command.getReservationId());
        cancelOrderLocked(command, reason);
    }

    private void cancelOrderLocked(ReservationWorkflowCommand command, String reason) {
        orderRepository.findById(command.getOrderId()).ifPresent(order -> {
            if (!"CANCELLED".equals(order.getStatus())) {
                order.setStatus("CANCELLED");
                orderRepository.save(order);
                outboxEventService.record("ORDER", command.getOrderId(), "ORDER_CANCELLED",
                        "order-events", command.getProductId(), payload(command, "ORDER_CANCELLED", reason));
            }
        });
    }

    @Override
    public RefundCompensationResult refundPayment(ReservationWorkflowCommand command, String reason) {
        PaymentRecord payment = paymentRepository.findById(command.getPaymentId()).orElse(null);
        if (payment != null && "FAILED".equals(payment.getStatus())) {
            // 보상하는 사이 입금이 취소되고 다시 입금되지 않았다. 돌려줄 돈이 없다.
            return RefundCompensationResult.builder().successful(true).status("NOTHING_TO_REFUND").build();
        }
        RefundCoordinator.RefundOutcome outcome = refundCoordinator.refund(
                command.getPaymentId(), "saga-" + command.getPaymentId(), reason);
        return RefundCompensationResult.builder()
                .successful(outcome.success())
                .status(outcome.code())
                .message(outcome.message())
                .build();
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordCompensationFailure(ReservationWorkflowCommand command, String activityName, String reason) {
        Map<String, Object> payload = payload(command, "COMPENSATION_FAILED", reason);
        payload.put("failedActivity", activityName);
        outboxEventService.record("WORKFLOW", command.getWorkflowId(), "COMPENSATION_FAILED_" + activityName,
                "reservation-events", command.getProductId(), payload);
    }

    @Override
    @Transactional(readOnly = true)
    public CompleteReservationResponse buildSuccessResponse(ReservationWorkflowCommand command) {
        InventoryReservationRecord reservation = reservationRepository.findById(command.getReservationId()).orElse(null);
        OrderRecord order = orderRepository.findById(command.getOrderId()).orElse(null);
        PaymentRecord payment = paymentRepository.findById(command.getPaymentId()).orElse(null);

        return CompleteReservationResponse.builder()
                .workflowId(command.getWorkflowId())
                .status("SUCCESS")
                .message("예약이 완료되었습니다")
                .correlationId(command.getCorrelationId())
                .reservation(CompleteReservationResponse.ReservationInfo.builder()
                        .reservationId(command.getReservationId())
                        .productId(command.getProductId())
                        .quantity(command.getQuantity())
                        .expiresAt(reservation != null ? reservation.getExpiresAt() : null)
                        .build())
                .order(CompleteReservationResponse.OrderInfo.builder()
                        .orderId(command.getOrderId())
                        .customerId(command.getCustomerId())
                        .status(order != null ? order.getStatus() : "PAID")
                        .createdAt(order != null ? order.getCreatedAt() : null)
                        .build())
                .payment(CompleteReservationResponse.PaymentInfo.builder()
                        .paymentId(command.getPaymentId())
                        .transactionId(payment != null ? payment.getTransactionId() : null)
                        .approvalNumber(payment != null ? payment.getApprovalNumber() : null)
                        .amount(command.getAmount())
                        .currency(command.getCurrency())
                        .paymentMethod(payment != null ? payment.getMethod() : command.getPaymentMethod())
                        .status(payment != null ? payment.getStatus() : "COMPLETED")
                        .processedAt(payment != null ? payment.getProcessedAt() : null)
                        .build())
                .build();
    }

    @Override
    public CompleteReservationResponse buildFailureResponse(ReservationWorkflowCommand command, String message) {
        return CompleteReservationResponse.builder()
                .workflowId(command.getWorkflowId())
                .status("FAILED")
                .message(message)
                .correlationId(command.getCorrelationId())
                .build();
    }

    private String inventoryKey(ReservationWorkflowCommand command) {
        return "inventory:" + command.getProductId();
    }

    private ReservationWorkflowStepResult paymentResult(PaymentRecord payment, boolean success, String message) {
        return ReservationWorkflowStepResult.builder()
                .success(success)
                .message(message)
                .paymentId(payment.getPaymentId())
                .orderId(payment.getOrderId())
                .reservationId(payment.getReservationId())
                .transactionId(payment.getTransactionId())
                .approvalNumber(payment.getApprovalNumber())
                .gatewayName(payment.getGatewayName())
                .amount(payment.getAmount())
                .currency(payment.getCurrency())
                // 닫는 중인 계좌는 입금을 기다리지 않는다. 결과가 확정될 때까지 짧은 간격으로 다시 조회한다.
                .status(isClosing(payment) ? "UNKNOWN" : payment.getStatus())
                .processedAt(payment.getProcessedAt())
                .expiresAt(virtualAccounts != null && "WAITING_FOR_DEPOSIT".equals(payment.getStatus())
                        ? virtualAccounts.deadline(payment) : null)
                .build();
    }

    private boolean isApprovedPayment(String status) {
        return "APPROVED".equals(status) || "COMPLETED".equals(status);
    }

    @Override
    public ReservationWorkflowStepResult verifyPaymentStatus(ReservationWorkflowCommand command) {
        paymentWriter.begin(command);
        PaymentGatewayResult observation;
        try {
            PaymentGatewayService gateway = paymentGatewayFactory.getGateway(command.getPaymentMethod());
            observation = command.getTossPaymentKey() != null && !command.getTossPaymentKey().isBlank()
                    ? gateway.getPaymentStatus(command.getTossPaymentKey())
                    : gateway.getPaymentStatusByPaymentId(command.getTossOrderId() != null ? command.getTossOrderId() : command.getOrderId());
        } catch (Exception failure) {
            observation = PaymentGatewayResult.unknown("Provider status lookup unavailable");
        }
        return recordObservation(command, observation);
    }

    private Map<String, Object> payload(ReservationWorkflowCommand command, String eventType) {
        return payload(command, eventType, null);
    }

    private void recordInventoryIssue(ReservationWorkflowCommand command,
                                      String issueType,
                                      RuntimeException failure) {
        try {
            inventorySyncIssueService.record(
                    command.getReservationId(),
                    command.getProductId(),
                    command.getQuantity(),
                    issueType,
                    failure
            );
        } catch (RuntimeException issueWriteFailure) {
            failure.addSuppressed(issueWriteFailure);
            log.error("Failed to persist inventory synchronization issue: reservationId={}, issueType={}",
                    command.getReservationId(), issueType, issueWriteFailure);
        }
    }

    private Map<String, Object> payload(ReservationWorkflowCommand command, String eventType, String reason) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("eventType", eventType);
        payload.put("workflowId", command.getWorkflowId());
        payload.put("correlationId", command.getCorrelationId());
        payload.put("reservationId", command.getReservationId());
        payload.put("orderId", command.getOrderId());
        payload.put("paymentId", command.getPaymentId());
        payload.put("productId", command.getProductId());
        payload.put("customerId", command.getCustomerId());
        payload.put("quantity", command.getQuantity());
        payload.put("amount", command.getAmount());
        payload.put("currency", command.getCurrency());
        payload.put("reason", reason);
        payload.put("createdAt", LocalDateTime.now().toString());
        return payload;
    }
}
