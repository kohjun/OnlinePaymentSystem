package com.example.payment.presentation.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.validation.annotation.Validated;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;

import com.example.payment.application.service.ReservationOrchestrator;
import com.example.payment.application.service.CompleteReservationGateway;
import com.example.payment.application.service.AmountMismatchException;
import com.example.payment.application.service.CheckoutPricingService;
import com.example.payment.application.service.IdempotencyConflictException;
import com.example.payment.presentation.dto.request.ReservationOnlyRequest;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.ReservationResponse;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import com.example.payment.infrastructure.util.RateLimiter;


@RestController
@RequestMapping("/api/reservations")
@RequiredArgsConstructor
@Slf4j
@Validated
public class ReservationController {

    private final ReservationOrchestrator reservationOrchestrator;
    private final CompleteReservationGateway completeReservationGateway;
    private final RateLimiter rateLimiter;
    private final CheckoutPricingService checkoutPricingService;
    private final AuthorizationGuard authorizationGuard;
    private final TossPaymentsProperties tossPaymentsProperties;

    @Value("${app.checkout.public-complete-enabled:false}")
    private boolean publicCompleteEnabled;

    @Value("${app.checkout.legacy-reservation-api-enabled:false}")
    private boolean legacyReservationApiEnabled;

    // ========================================
    // 새로운 통합 API (권장 방식)
    // ========================================

    /**
     * 통합 예약 플로우 - 재고선점부터 결제확정까지 한번에
     * POST /api/reservations/complete
     */
    @PostMapping("/complete")
    public ResponseEntity<CompleteReservationResponse> createCompleteReservation(
            @Valid @RequestBody CompleteReservationRequest request) {  // 수정된 DTO 사용

        if (!publicCompleteEnabled) {
            log.warn("Blocked direct complete reservation API call: customerId={}, productId={}",
                    request.getCustomerId(), request.getProductId());
            return ResponseEntity.status(HttpStatus.GONE).body(CompleteReservationResponse.builder()
                    .status("FAILED")
                    .errorCode("DIRECT_COMPLETE_DISABLED")
                    .message("Direct complete reservation API is disabled. Use Toss Payments intent/confirm checkout.")
                    .correlationId(request.getCorrelationId())
                    .build());
        }

        String paymentMethodProblem = tossPaymentsProperties.paymentMethodProblem(
                request.getPaymentInfo().getPaymentMethod());
        if (paymentMethodProblem != null) {
            return ResponseEntity.badRequest().body(CompleteReservationResponse.builder()
                    .status("FAILED")
                    .errorCode("VIRTUAL_ACCOUNT_DISABLED")
                    .message(paymentMethodProblem)
                    .correlationId(request.getCorrelationId())
                    .build());
        }

        request.setCustomerId(authorizationGuard.currentCustomerId());

        log.info("Complete reservation request: customerId={}, productId={}, quantity={}, amount={}",
                request.getCustomerId(), request.getProductId(), request.getQuantity(),
                request.getPaymentInfo().getAmount());

        // 속도 제한 확인
        String rateLimitKey = request.getCustomerId() + ":" + request.getProductId();
        if (!rateLimiter.allowRequest(rateLimitKey)) {
            log.warn("Rate limit exceeded for complete reservation: customerId={}, productId={}",
                    request.getCustomerId(), request.getProductId());

            return ResponseEntity.status(429).body(
                    CompleteReservationResponse.failed("요청이 너무 많습니다. 잠시 후 다시 시도해주세요.")
            );
        }

        // 오케스트레이터에 전체 플로우 위임
        CompleteReservationResponse result;
        try {
            checkoutPricingService.applyProductPrice(request, true);
            result = completeReservationGateway.processCompleteReservation(request);
        } catch (AmountMismatchException e) {
            return ResponseEntity.status(409).body(CompleteReservationResponse.builder()
                    .status("FAILED")
                    .errorCode("AMOUNT_MISMATCH")
                    .message(e.getMessage())
                    .correlationId(request.getCorrelationId())
                    .build());
        } catch (IdempotencyConflictException e) {
            return ResponseEntity.status(409).body(CompleteReservationResponse.builder()
                    .status("FAILED")
                    .errorCode("IDEMPOTENCY_KEY_CONFLICT")
                    .message(e.getMessage())
                    .correlationId(request.getCorrelationId())
                    .build());
        }

        // 응답 처리
        if ("SUCCESS".equals(result.getStatus())) {
            log.info("Complete reservation succeeded: reservationId={}, orderId={}, paymentId={}",
                    result.getReservation().getReservationId(),
                    result.getOrder().getOrderId(),
                    result.getPayment().getPaymentId());
            return ResponseEntity.ok(result);
        } else if ("PENDING".equals(result.getStatus())) {
            log.info("Complete reservation workflow pending: workflowId={}", result.getWorkflowId());
            return ResponseEntity.accepted().body(result);
        } else {
            log.warn("Complete reservation failed: customerId={}, productId={}, reason={}",
                    request.getCustomerId(), request.getProductId(), result.getMessage());
            return ResponseEntity.badRequest().body(result);
        }
    }

    @GetMapping("/workflows/{workflowId}")
    public ResponseEntity<CompleteReservationResponse> getWorkflowStatus(@PathVariable String workflowId) {
        authorizationGuard.requireWorkflowAccess(workflowId);
        CompleteReservationResponse response = completeReservationGateway.getWorkflowStatus(workflowId);
        if (response == null) {
            return ResponseEntity.notFound().build();
        }
        if ("PENDING".equals(response.getStatus())) {
            return ResponseEntity.accepted().body(response);
        }
        return ResponseEntity.ok(response);
    }

    // ========================================
    // 기존 단계별 API (하위 호환성 유지)
    // ========================================

    /**
     * 재고 선점만 (기존 API 유지)
     * POST /api/reservations
     */
    @PostMapping
    public ResponseEntity<ReservationResponse> reserveInventory(  // 변경된 Response 타입
                                                                  @Valid @RequestBody ReservationOnlyRequest request) {  // 변경된 Request 타입

        if (!legacyReservationApiEnabled) {
            return ResponseEntity.status(HttpStatus.GONE).body(ReservationResponse.failed(
                    request.getProductId(), request.getQuantity(), "DIRECT_RESERVATION_DISABLED",
                    "단독 재고 예약 API는 비활성화되어 있습니다. 마켓플레이스 Toss 결제를 이용해 주세요."
            ));
        }

        request.setCustomerId(authorizationGuard.currentCustomerId());
        log.info("Inventory reservation request: productId={}, customerId={}, quantity={}",
                request.getProductId(), request.getCustomerId(), request.getQuantity());

        // 속도 제한 확인
        String rateLimitKey = request.getCustomerId() + ":" + request.getProductId();
        if (!rateLimiter.allowRequest(rateLimitKey)) {
            log.warn("Rate limit exceeded for inventory reservation: customerId={}, productId={}",
                    request.getCustomerId(), request.getProductId());

            return ResponseEntity.status(429).body(
                    ReservationResponse.failed(request.getProductId(), request.getQuantity(),
                            "RATE_LIMIT_EXCEEDED", "너무 많은 요청입니다. 잠시 후 다시 시도해주세요.")
            );
        }

        // 오케스트레이터를 통해 개별 예약 처리
        ReservationResponse response = reservationOrchestrator.createInventoryReservationOnly(
                request.getProductId(),
                request.getCustomerId(),
                request.getQuantity(),
                request.getClientId()
        );

        // 응답 처리
        if ("SUCCESS".equals(response.getStatus())) {
            log.info("Inventory reservation successful: reservationId={}, customerId={}",
                    response.getReservationId(), request.getCustomerId());
            return ResponseEntity.ok(response);
        } else {
            log.warn("Inventory reservation failed: productId={}, customerId={}, reason={}",
                    request.getProductId(), request.getCustomerId(), response.getMessage());
            return ResponseEntity.status(409).body(response); // Conflict
        }
    }

    /**
     * 예약 상태 조회
     * GET /api/reservations/{reservationId}
     */
    @GetMapping("/{reservationId}")
    public ResponseEntity<ReservationResponse> getReservationStatus(@PathVariable String reservationId) {  // 변경된 Response 타입

        authorizationGuard.requireReservationAccess(reservationId);
        log.debug("Getting reservation status: reservationId={}", reservationId);

        // 오케스트레이터를 통해 통합된 상태 조회
        ReservationResponse response = reservationOrchestrator.getReservationStatus(reservationId);

        if (response != null) {
            return ResponseEntity.ok(response);
        } else {
            log.warn("Reservation not found: reservationId={}", reservationId);
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 통합 예약 결과 조회 (예약→주문→결제 정보 모두 포함)
     * GET /api/reservations/{reservationId}/complete
     */
    @GetMapping("/{reservationId}/complete")
    public ResponseEntity<CompleteReservationResponse> getCompleteReservationStatus(@PathVariable String reservationId) {

        authorizationGuard.requireReservationAccess(reservationId);
        log.debug("Getting complete reservation status: reservationId={}", reservationId);

        CompleteReservationResponse response = reservationOrchestrator.getCompleteReservationStatus(reservationId);

        if (response != null) {
            return ResponseEntity.ok(response);
        } else {
            log.warn("Complete reservation not found: reservationId={}", reservationId);
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 예약 취소 (사용자 요청)
     * DELETE /api/reservations/{reservationId}
     */
    @DeleteMapping("/{reservationId}")
    public ResponseEntity<String> cancelReservation(@PathVariable String reservationId,
                                                    @RequestParam String customerId,
                                                    @RequestParam(required = false) String reason) {

        if (!legacyReservationApiEnabled) {
            return ResponseEntity.status(HttpStatus.GONE).body(
                    "단독 예약 취소 API는 비활성화되어 있습니다. 주문 취소·환불 절차를 이용해 주세요."
            );
        }

        // customerId 파라미터가 호출자 본인인지 확인한 뒤, 그 예약이 실제로
        // 호출자의 것인지까지 확인한다. 후자가 없으면 남의 예약에 취소를 걸어도
        // 서비스 계층이 조용히 false를 반환하고 200 OK가 나간다.
        // requireReservationAccess는 예약이 없으면 404, 소유자가 아니면 403을
        // 던지고 보안 감사 이벤트를 남긴다.
        authorizationGuard.requireCustomerAccess(customerId);
        authorizationGuard.requireReservationAccess(reservationId);

        // 예약 생성 경로와 마찬가지로 클라이언트가 보낸 customerId를 그대로
        // 하위 계층에 넘기지 않는다. 인증된 신원을 넘겨야 서비스의 소유권
        // 확인이 실제 의미를 갖는다.
        String actingCustomerId = authorizationGuard.currentCustomerId();

        log.info("Reservation cancellation requested: reservationId={}, customerId={}, reason={}",
                reservationId, actingCustomerId, reason);

        try {
            String cancelReason = reason != null ? reason : "고객 요청";

            // 오케스트레이터를 통해 통합 취소 처리 (주문/결제도 함께 취소)
            boolean cancelled = reservationOrchestrator.cancelCompleteReservation(
                    reservationId,
                    actingCustomerId,
                    cancelReason
            );

            if (cancelled) {
                log.info("Reservation cancelled successfully: reservationId={}", reservationId);
                return ResponseEntity.ok("예약이 취소되었습니다. 관련 주문 및 결제도 함께 취소되었습니다.");
            } else {
                log.warn("Failed to cancel reservation: reservationId={}, customerId={}",
                        reservationId, customerId);
                return ResponseEntity.badRequest().body(
                        "예약 취소에 실패했습니다. 이미 확정되었거나 존재하지 않는 예약입니다.");
            }

        } catch (Exception e) {
            log.error("Error cancelling reservation: reservationId={}, customerId={}",
                    reservationId, customerId, e);
            return ResponseEntity.internalServerError().body("시스템 오류가 발생했습니다.");
        }
    }

    /**
     * 고객의 활성 예약 목록 조회
     * GET /api/reservations/customer/{customerId}/active
     */
    @GetMapping("/customer/{customerId}/active")
    public ResponseEntity<java.util.List<ReservationResponse>> getActiveReservations(
            @PathVariable String customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {

        authorizationGuard.requireCustomerAccess(customerId);
        log.debug("Getting active reservations for customer: customerId={}, page={}, size={}",
                customerId, page, size);

        try {
            java.util.List<ReservationResponse> reservations =
                    reservationOrchestrator.getActiveReservationsByCustomer(customerId, page, size);

            return ResponseEntity.ok(reservations);

        } catch (Exception e) {
            log.error("Error getting active reservations for customer: customerId={}", customerId, e);
            return ResponseEntity.internalServerError().body(java.util.Collections.emptyList());
        }
    }

    /**
     * 고객의 완료된 예약 목록 조회 (주문/결제 포함)
     * GET /api/reservations/customer/{customerId}/complete
     */
    @GetMapping("/customer/{customerId}/complete")
    public ResponseEntity<java.util.List<CompleteReservationResponse>> getCompleteReservations(
            @PathVariable String customerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {

        authorizationGuard.requireCustomerAccess(customerId);
        log.debug("Getting complete reservations for customer: customerId={}, page={}, size={}",
                customerId, page, size);

        try {
            java.util.List<CompleteReservationResponse> reservations =
                    reservationOrchestrator.getCompleteReservationsByCustomer(customerId, page, size);

            return ResponseEntity.ok(reservations);

        } catch (Exception e) {
            log.error("Error getting complete reservations for customer: customerId={}", customerId, e);
            return ResponseEntity.internalServerError().body(java.util.Collections.emptyList());
        }
    }

    // ========================================
    // 관리자용 API들 (선택적)
    // ========================================

    /**
     * 상품별 예약 통계 조회 (관리자용)
     * GET /api/reservations/product/{productId}/stats
     */
    @GetMapping("/product/{productId}/stats")
    public ResponseEntity<java.util.Map<String, Object>> getReservationStats(@PathVariable String productId) {

        authorizationGuard.requireAdmin();
        log.debug("Getting reservation stats for product: productId={}", productId);

        try {
            java.util.Map<String, Object> stats = reservationOrchestrator.getReservationStatsByProduct(productId);
            return ResponseEntity.ok(stats);

        } catch (Exception e) {
            log.error("Error getting reservation stats for product: productId={}", productId, e);
            return ResponseEntity.internalServerError().body(
                    java.util.Map.of("error", "통계 조회 실패: " + e.getMessage())
            );
        }
    }

    /**
     * 시스템 예약 현황 조회 (관리자용)
     * GET /api/reservations/system/status
     */
    @GetMapping("/system/status")
    public ResponseEntity<java.util.Map<String, Object>> getSystemReservationStatus() {

        authorizationGuard.requireAdmin();
        log.debug("Getting system reservation status");

        try {
            java.util.Map<String, Object> status = reservationOrchestrator.getSystemReservationStatus();
            return ResponseEntity.ok(status);

        } catch (Exception e) {
            log.error("Error getting system reservation status", e);
            return ResponseEntity.internalServerError().body(
                    java.util.Map.of("error", "시스템 상태 조회 실패: " + e.getMessage())
            );
        }
    }

    // ========================================
    // 헬스체크 및 정보 API
    // ========================================

    /**
     * 예약 서비스 헬스체크
     * GET /api/reservations/health
     */
    @GetMapping("/health")
    public ResponseEntity<java.util.Map<String, Object>> healthCheck() {

        try {
            java.util.Map<String, Object> health = java.util.Map.of(
                    "status", "UP",
                    "service", "ReservationService",
                    "timestamp", System.currentTimeMillis(),
                    "version", "1.0"
            );

            return ResponseEntity.ok(health);

        } catch (Exception e) {
            log.error("Health check failed", e);
            return ResponseEntity.internalServerError().body(
                    java.util.Map.of(
                            "status", "DOWN",
                            "error", e.getMessage(),
                            "timestamp", System.currentTimeMillis()
                    )
            );
        }
    }
}
