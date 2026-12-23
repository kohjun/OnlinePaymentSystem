package com.example.payment.application.temporal;

import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CompleteReservationWorkflowTest {

    private static final String TASK_QUEUE = "test-payment-reservation";

    @Test
    void process_completesSuccessfulWorkflow() {
        SuccessfulActivities activities = new SuccessfulActivities();

        CompleteReservationResponse response = runWorkflow(activities);

        assertEquals("SUCCESS", response.getStatus());
        assertEquals("complete-reservation:test-key", response.getWorkflowId());
    }

    @Test
    void process_paymentFailureCancelsOrderAndReservation() {
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.PAYMENT);

        CompleteReservationResponse response = runWorkflow(activities);

        assertEquals("FAILED", response.getStatus());
        assertEquals(1, activities.cancelOrderCalls.get());
        assertEquals(1, activities.cancelReservationCalls.get());
        assertEquals(0, activities.refundPaymentCalls.get());
    }

    @Test
    void process_rejectedSeatClaimCancelsWithoutCharging() {
        AtomicInteger authorizations = new AtomicInteger();
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.NONE) {
            @Override public ReservationWorkflowStepResult reserveInventory(ReservationWorkflowCommand command) {
                throw new org.springframework.dao.DataIntegrityViolationException("seat already sold");
            }
            @Override public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
                authorizations.incrementAndGet();
                return super.processPayment(command);
            }
        };

        assertEquals("FAILED", runWorkflow(activities).getStatus());
        assertEquals(0, authorizations.get());
        assertEquals(0, activities.refundPaymentCalls.get());
        assertEquals(1, activities.cancelOrderCalls.get());
        assertEquals(1, activities.cancelReservationCalls.get());
    }

    @Test
    void process_inventoryConfirmationFailureRefundsAndCancels() {
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.CONFIRM_INVENTORY);

        CompleteReservationResponse response = runWorkflow(activities);

        assertEquals("FAILED", response.getStatus());
        assertEquals(1, activities.refundPaymentCalls.get());
        assertEquals(1, activities.cancelOrderCalls.get());
        assertEquals(1, activities.cancelReservationCalls.get());
    }

    @Test
    void process_refundFailurePreservesOrderAndInventoryForManualRecovery() {
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.CONFIRM_INVENTORY) {
            @Override
            public RefundCompensationResult refundPayment(ReservationWorkflowCommand command, String reason) {
                refundPaymentCalls.incrementAndGet();
                return RefundCompensationResult.builder()
                        .successful(false)
                        .status("REFUND_UNKNOWN")
                        .message("provider timeout")
                        .build();
            }
        };

        CompleteReservationResponse response;
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            Worker worker = environment.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
            environment.start();
            var workflow = environment.getWorkflowClient().newWorkflowStub(CompleteReservationWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("unknown-refund").build());
            WorkflowClient.start(workflow::process, request());
            environment.sleep(java.time.Duration.ofSeconds(25));
            response = workflow.getResult();
            assertEquals("REFUND_RECONCILING", response.getPhase());
            io.temporal.client.WorkflowStub.fromTyped(workflow).terminate("test completed");
        }
        assertEquals("PENDING", response.getStatus());
        org.junit.jupiter.api.Assertions.assertTrue(activities.refundPaymentCalls.get() >= 1);
        assertEquals(0, activities.cancelOrderCalls.get());
        assertEquals(0, activities.cancelReservationCalls.get());
    }

    @Test
    void unknownApprovalQueriesUntilApprovedWithoutReauthorizationOrRelease() {
        AtomicInteger authorizations = new AtomicInteger();
        AtomicInteger queries = new AtomicInteger();
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.PAYMENT) {
            @Override public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
                authorizations.incrementAndGet();
                return ReservationWorkflowStepResult.builder().status("UNKNOWN").build();
            }
            @Override public ReservationWorkflowStepResult verifyPaymentStatus(ReservationWorkflowCommand command) {
                if (queries.incrementAndGet() < 3) throw new IllegalStateException("lookup unavailable");
                return ReservationWorkflowStepResult.success("approved");
            }
        };
        assertEquals("SUCCESS", runWorkflow(activities).getStatus());
        assertEquals(1, authorizations.get());
        assertEquals(0, activities.cancelOrderCalls.get());
        assertEquals(0, activities.cancelReservationCalls.get());
    }

    @Test
    void unknownRefundResumesCompensationOnlyAfterConfirmation() {
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.CONFIRM_INVENTORY) {
            @Override public RefundCompensationResult refundPayment(ReservationWorkflowCommand command, String reason) {
                int attempt = refundPaymentCalls.incrementAndGet();
                assertEquals(0, cancelReservationCalls.get());
                return RefundCompensationResult.builder().successful(attempt >= 3)
                        .status(attempt >= 3 ? "REFUND_SUCCEEDED" : "REFUND_UNKNOWN").build();
            }
        };
        assertEquals("FAILED", runWorkflow(activities).getStatus());
        assertEquals(3, activities.refundPaymentCalls.get());
        assertEquals(1, activities.cancelReservationCalls.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void prolongedUncertaintyRequiresReviewWithoutReleasingInventory(boolean refundPending) {
        AtomicInteger authorizations = new AtomicInteger();
        AtomicInteger observations = new AtomicInteger();
        ConfigurableActivities activities = new ConfigurableActivities(FailStep.CONFIRM_INVENTORY) {
            @Override public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
                authorizations.incrementAndGet();
                return refundPending ? ReservationWorkflowStepResult.success("approved")
                        : ReservationWorkflowStepResult.builder().status("UNKNOWN").build();
            }
            @Override public ReservationWorkflowStepResult verifyPaymentStatus(ReservationWorkflowCommand command) {
                observations.incrementAndGet();
                return ReservationWorkflowStepResult.builder().status("UNKNOWN").build();
            }
            @Override public RefundCompensationResult refundPayment(ReservationWorkflowCommand command, String reason) {
                observations.incrementAndGet();
                return RefundCompensationResult.builder().successful(false).status("REFUND_UNKNOWN").build();
            }
        };
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            Worker worker = environment.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
            environment.start();
            var workflow = environment.getWorkflowClient().newWorkflowStub(CompleteReservationWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE)
                            .setWorkflowId("long-pending-" + refundPending).build());
            WorkflowClient.start(workflow::process, request());
            try {
                environment.sleep(java.time.Duration.ofMinutes(31));
                var pending = workflow.getResult();
                assertEquals("PENDING", pending.getStatus());
                assertEquals("MANUAL_REVIEW", pending.getPhase());
                assertEquals(900, pending.getRetryAfterSeconds());
                int previousObservations = observations.get();
                environment.sleep(java.time.Duration.ofMinutes(16));
                assertEquals("PENDING", workflow.getResult().getStatus());
                org.junit.jupiter.api.Assertions.assertTrue(observations.get() > previousObservations);
                assertEquals(1, authorizations.get());
                assertEquals(0, activities.cancelOrderCalls.get());
                assertEquals(0, activities.cancelReservationCalls.get());
            } finally {
                io.temporal.client.WorkflowStub.fromTyped(workflow).terminate("test completed");
            }
        }
    }

    @Test
    void sixtyDaysOfUncertaintyStaysInsideTemporalHistoryLimitAndStillRecovers() {
        var activities = new WorkflowHistoryFixtures.UnknownUntil(java.time.Duration.ofDays(60));
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            Worker worker = environment.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
            environment.start();
            var workflow = environment.getWorkflowClient().newWorkflowStub(CompleteReservationWorkflow.class,
                    WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("sixty-day-pending").build());
            WorkflowClient.start(workflow::process, request());

            environment.sleep(java.time.Duration.ofDays(3));
            var pending = workflow.getResult();
            assertEquals("MANUAL_REVIEW", pending.getPhase());
            assertEquals(7200, pending.getRetryAfterSeconds());

            var completed = io.temporal.client.WorkflowStub.fromTyped(workflow)
                    .getResult(CompleteReservationResponse.class);
            assertEquals("SUCCESS", completed.getStatus());
            int events = environment.getWorkflowClient().fetchHistory("sixty-day-pending")
                    .getHistory().getEventsCount();
            // 경고 기준(10,240)과 강제 종료 상한(51,200) 모두 아래에 있어야 한다.
            // 15분 고정 간격이면 같은 기간에 약 7만 개가 쌓인다.
            org.junit.jupiter.api.Assertions.assertTrue(events < 10_240, "history events: " + events);
        }
    }

    /** 토스는 만료된 계좌에 웹훅을 보내지 않는다. 신호가 없어도 기한에 깨어나 재고를 돌려놓아야 한다. */
    @Test
    void missedDepositDeadlineReleasesInventoryWithoutAnySignal() {
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            WaitingForDeposit activities = new WaitingForDeposit(environment, java.time.Duration.ofHours(24));
            CompleteReservationWorkflow workflow = startWaiting(environment, activities, "deposit-expiry");

            environment.sleep(java.time.Duration.ofHours(23));
            assertEquals("PENDING", workflow.getResult().getStatus());
            // 입금은 며칠 걸릴 수 있어 수동 검토로 넘기지 않는다.
            assertEquals("WAITING_FOR_DEPOSIT", workflow.getResult().getPhase());
            assertEquals(0, activities.cancelReservationCalls.get());

            environment.sleep(java.time.Duration.ofMinutes(61));
            assertEquals("FAILED", workflow.getResult().getStatus());
            assertEquals(1, activities.cancelReservationCalls.get());
            assertEquals(1, activities.cancelOrderCalls.get());
            assertEquals(0, activities.refundPaymentCalls.get());
            int events = environment.getWorkflowClient().fetchHistory("deposit-expiry").getHistory().getEventsCount();
            org.junit.jupiter.api.Assertions.assertTrue(events < 3_000, "history events: " + events);
        }
    }

    /** 입금 웹훅의 신호를 받으면 다음 조회 시각을 기다리지 않고 주문을 끝낸다. */
    @Test
    void depositSignalCompletesTheOrderBeforeTheNextPoll() {
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            WaitingForDeposit activities = new WaitingForDeposit(environment, java.time.Duration.ofHours(24));
            CompleteReservationWorkflow workflow = startWaiting(environment, activities, "deposit-signal");
            environment.sleep(java.time.Duration.ofHours(3));
            int queries = activities.queries.get();

            activities.deposited = true;
            workflow.recheckPayment();
            environment.sleep(java.time.Duration.ofSeconds(5));

            assertEquals("SUCCESS", workflow.getResult().getStatus());
            assertEquals(queries + 1, activities.queries.get());
            assertEquals(0, activities.cancelReservationCalls.get());
        }
    }

    private CompleteReservationWorkflow startWaiting(TestWorkflowEnvironment environment, WaitingForDeposit activities, String id) {
        Worker worker = environment.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
        worker.registerActivitiesImplementations(activities);
        environment.start();
        var workflow = environment.getWorkflowClient().newWorkflowStub(CompleteReservationWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(id).build());
        WorkflowClient.start(workflow::process, request());
        return workflow;
    }

    static class WaitingForDeposit extends ConfigurableActivities {
        private final TestWorkflowEnvironment environment;
        private final java.time.Instant deadline;
        final AtomicInteger queries = new AtomicInteger();
        volatile boolean deposited;

        WaitingForDeposit(TestWorkflowEnvironment environment, java.time.Duration validFor) {
            super(FailStep.NONE);
            this.environment = environment;
            this.deadline = java.time.Instant.ofEpochMilli(environment.currentTimeMillis()).plus(validFor);
        }

        @Override
        public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
            return waiting();
        }

        @Override
        public ReservationWorkflowStepResult verifyPaymentStatus(ReservationWorkflowCommand command) {
            queries.incrementAndGet();
            if (deposited) return ReservationWorkflowStepResult.success("deposited");
            return environment.currentTimeMillis() > deadline.toEpochMilli()
                    ? ReservationWorkflowStepResult.builder().status("FAILED").message("expired").build() : waiting();
        }

        private ReservationWorkflowStepResult waiting() {
            return ReservationWorkflowStepResult.builder().status("WAITING_FOR_DEPOSIT")
                    .expiresAt(java.time.LocalDateTime.ofInstant(deadline, java.time.ZoneOffset.UTC)).build();
        }
    }

    private CompleteReservationResponse runWorkflow(CompleteReservationActivities activities) {
        try (TestWorkflowEnvironment environment = TestWorkflowEnvironment.newInstance()) {
            Worker worker = environment.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(CompleteReservationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
            environment.start();

            WorkflowClient client = environment.getWorkflowClient();
            CompleteReservationWorkflow workflow = client.newWorkflowStub(
                    CompleteReservationWorkflow.class,
                    WorkflowOptions.newBuilder()
                            .setTaskQueue(TASK_QUEUE)
                            .setWorkflowId("complete-reservation:test-key")
                            .build()
            );

            return workflow.process(request());
        }
    }

    private CompleteReservationRequest request() {
        return CompleteReservationRequest.builder()
                .idempotencyKey("test-key")
                .correlationId("COR-test")
                .productId("PROD-001")
                .customerId("CUS-001")
                .quantity(1)
                .clientId("test")
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(new BigDecimal("100.00"))
                        .currency("KRW")
                        .paymentMethod("CREDIT_CARD")
                        .build())
                .build();
    }

    static class SuccessfulActivities implements CompleteReservationActivities {
        @Override
        public ReservationWorkflowStepResult reserveInventory(ReservationWorkflowCommand command) {
            return ReservationWorkflowStepResult.success("reserved");
        }

        @Override
        public ReservationWorkflowStepResult createOrder(ReservationWorkflowCommand command) {
            return ReservationWorkflowStepResult.success("order");
        }

        @Override
        public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
            return ReservationWorkflowStepResult.success("payment");
        }

        @Override
        public ReservationWorkflowStepResult confirmInventory(ReservationWorkflowCommand command) {
            return ReservationWorkflowStepResult.success("confirmed");
        }

        @Override
        public ReservationWorkflowStepResult markOrderPaid(ReservationWorkflowCommand command) {
            return ReservationWorkflowStepResult.success("paid");
        }

        @Override
        public void cancelReservation(ReservationWorkflowCommand command, String reason) {
        }

        @Override
        public void cancelOrder(ReservationWorkflowCommand command, String reason) {
        }

        @Override
        public RefundCompensationResult refundPayment(ReservationWorkflowCommand command, String reason) {
            return RefundCompensationResult.builder().successful(true).status("REFUND_SUCCEEDED").build();
        }

        @Override
        public void recordCompensationFailure(ReservationWorkflowCommand command, String activityName, String reason) {
        }

        @Override
        public CompleteReservationResponse buildSuccessResponse(ReservationWorkflowCommand command) {
            return CompleteReservationResponse.builder()
                    .workflowId(command.getWorkflowId())
                    .status("SUCCESS")
                    .build();
        }

        @Override
        public CompleteReservationResponse buildFailureResponse(ReservationWorkflowCommand command, String message) {
            return CompleteReservationResponse.builder()
                    .workflowId(command.getWorkflowId())
                    .status("FAILED")
                    .message(message)
                    .build();
        }

        @Override
        public ReservationWorkflowStepResult verifyPaymentStatus(ReservationWorkflowCommand command) {
            return ReservationWorkflowStepResult.success("verified");
        }
    }

    enum FailStep {
        NONE,
        PAYMENT,
        CONFIRM_INVENTORY
    }

    static class ConfigurableActivities extends SuccessfulActivities {
        private final FailStep failStep;
        protected final AtomicInteger cancelReservationCalls = new AtomicInteger();
        protected final AtomicInteger cancelOrderCalls = new AtomicInteger();
        protected final AtomicInteger refundPaymentCalls = new AtomicInteger();

        ConfigurableActivities(FailStep failStep) {
            this.failStep = failStep;
        }

        @Override
        public ReservationWorkflowStepResult processPayment(ReservationWorkflowCommand command) {
            if (failStep == FailStep.PAYMENT) {
                return ReservationWorkflowStepResult.builder().status("FAILED").message("declined").build();
            }
            return super.processPayment(command);
        }

        @Override
        public ReservationWorkflowStepResult confirmInventory(ReservationWorkflowCommand command) {
            if (failStep == FailStep.CONFIRM_INVENTORY) {
                return ReservationWorkflowStepResult.failure("inventory confirmation failed");
            }
            return super.confirmInventory(command);
        }

        @Override
        public void cancelReservation(ReservationWorkflowCommand command, String reason) {
            cancelReservationCalls.incrementAndGet();
        }

        @Override
        public void cancelOrder(ReservationWorkflowCommand command, String reason) {
            cancelOrderCalls.incrementAndGet();
        }

        @Override
        public RefundCompensationResult refundPayment(ReservationWorkflowCommand command, String reason) {
            refundPaymentCalls.incrementAndGet();
            return RefundCompensationResult.builder().successful(true).status("REFUND_SUCCEEDED").build();
        }

        @Override
        public ReservationWorkflowStepResult verifyPaymentStatus(ReservationWorkflowCommand command) {
            if (failStep == FailStep.PAYMENT) {
                return ReservationWorkflowStepResult.builder().status("FAILED").message("declined").build();
            }
            return super.verifyPaymentStatus(command);
        }
    }
}
