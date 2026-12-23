package com.example.payment.application.service;

import com.example.payment.application.temporal.CompleteReservationWorkflow;
import com.example.payment.infrastructure.temporal.TemporalProperties;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.temporal.enabled", havingValue = "true", matchIfMissing = true)
public class TemporalCompleteReservationGateway implements CompleteReservationGateway {

    private static final long DEPOSIT_POLL_MILLIS = 500;

    private final WorkflowClient workflowClient;
    private final TemporalProperties temporalProperties;
    private final CompleteReservationIdempotencyService idempotencyService;

    @Override
    public CompleteReservationResponse processCompleteReservation(CompleteReservationRequest request) {
        String workflowId = idempotencyService.workflowId(request);
        CompleteReservationIdempotencyService.IdempotencyDecision idempotency =
                idempotencyService.prepare(request, workflowId);
        if (idempotency.getReplayResponse() != null) {
            return idempotency.getReplayResponse();
        }
        workflowId = idempotency.getWorkflowId();

        CompleteReservationWorkflow workflow = workflowClient.newWorkflowStub(
                CompleteReservationWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(temporalProperties.getTaskQueue())
                        .setWorkflowId(workflowId)
                        .setWorkflowIdReusePolicy(io.temporal.api.enums.v1.WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                        .build()
        );

        try {
            // Also retries a start lost between DB commit and Temporal acknowledgement.
            WorkflowClient.start(workflow::process, request);
        } catch (WorkflowExecutionAlreadyStarted alreadyStarted) {
            log.info("Workflow already started: workflowId={}", workflowId);
        }

        try {
            CompleteReservationResponse response = awaitResult(WorkflowStub.fromTyped(workflow),
                    VirtualAccountPolicy.isVirtualAccount(request.getPaymentInfo().getPaymentMethod()));
            idempotencyService.recordResponse(request, response);
            return response;
        } catch (TimeoutException e) {
            CompleteReservationResponse response = pending(workflowId, request.getCorrelationId(), "workflow is still running");
            idempotencyService.recordResponse(request, response);
            return response;
        } catch (Exception e) {
            log.error("Failed to get workflow result: workflowId={}", workflowId, e);
            CompleteReservationResponse existing = getWorkflowStatus(workflowId);
            CompleteReservationResponse response = existing != null ? existing : CompleteReservationResponse.builder()
                    .workflowId(workflowId)
                    .status("PENDING")
                    .phase("PAYMENT_RECONCILING")
                    .message("Workflow result lookup unavailable")
                    .correlationId(request.getCorrelationId())
                    .build();
            idempotencyService.recordResponse(request, response);
            return response;
        }
    }

    /**
     * 가상계좌는 입금될 때까지 워크플로가 끝나지 않는다. 계좌가 발급되면 남은 시간을 기다리지 않고 바로 돌려준다.
     */
    private CompleteReservationResponse awaitResult(WorkflowStub workflow, boolean virtualAccount) throws TimeoutException {
        long remainingMillis = TimeUnit.SECONDS.toMillis(temporalProperties.getResultWaitTimeoutSeconds());
        if (!virtualAccount) {
            return workflow.getResult(remainingMillis, TimeUnit.MILLISECONDS, CompleteReservationResponse.class);
        }
        while (true) {
            long slice = Math.min(remainingMillis, DEPOSIT_POLL_MILLIS);
            try {
                return workflow.getResult(slice, TimeUnit.MILLISECONDS, CompleteReservationResponse.class);
            } catch (TimeoutException running) {
                remainingMillis -= slice;
                if (remainingMillis <= 0 || waitingForDeposit(workflow)) {
                    throw running;
                }
            }
        }
    }

    private boolean waitingForDeposit(WorkflowStub workflow) {
        try {
            return "PENDING:WAITING_FOR_DEPOSIT".equals(workflow.query("getStatus", String.class));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @Override
    public CompleteReservationResponse recheckPayment(String workflowId) {
        try {
            WorkflowStub workflow = workflowClient.newUntypedWorkflowStub(workflowId);
            try {
                workflow.signal("recheckPayment");
            } catch (WorkflowNotFoundException finished) {
                // 이미 끝난 워크플로는 신호를 받지 않는다. 아래에서 저장된 결과를 읽는다.
                log.debug("Workflow already finished: workflowId={}", workflowId);
            }
            return workflow.getResult(temporalProperties.getResultWaitTimeoutSeconds(), TimeUnit.SECONDS,
                    CompleteReservationResponse.class);
        } catch (TimeoutException running) {
            return pending(workflowId, null, "workflow is still running");
        } catch (RuntimeException unavailable) {
            log.warn("Workflow recheck unavailable: workflowId={}", workflowId, unavailable);
            return getWorkflowStatus(workflowId);
        }
    }

    @Override
    public CompleteReservationResponse getWorkflowStatus(String workflowId) {
        try {
            CompleteReservationWorkflow workflow = workflowClient.newWorkflowStub(
                    CompleteReservationWorkflow.class,
                    workflowId
            );
            CompleteReservationResponse result = workflow.getResult();
            if (result != null) {
                return result;
            }
            return pending(workflowId, null, workflow.getStatus());
        } catch (Exception e) {
            log.warn("Workflow status lookup failed: workflowId={}", workflowId, e);
            return pending(workflowId, null, "Workflow status lookup unavailable");
        }
    }

    private CompleteReservationResponse pending(String workflowId, String correlationId, String message) {
        return CompleteReservationResponse.builder()
                .workflowId(workflowId)
                .status("PENDING")
                .phase("PAYMENT_RECONCILING")
                .retryAfterSeconds(5)
                .message(message)
                .correlationId(correlationId)
                .build();
    }

    private String workflowId(String idempotencyKey) {
        UUID uuid = UUID.nameUUIDFromBytes(("complete-reservation:" + idempotencyKey).getBytes(StandardCharsets.UTF_8));
        return "complete-reservation-" + uuid;
    }
}
