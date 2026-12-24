package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import com.example.payment.infrastructure.security.apikey.ApiProblemWriter;
import com.example.payment.infrastructure.tenancy.TenantContext;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.presentation.error.ApiProblems;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;

/** v1 컨트롤러의 오류를 계약에 있는 코드로만 돌려준다. 마켓 API의 오류 형식과 섞이지 않게 먼저 처리한다. */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackageClasses = ApiV1ExceptionHandler.class)
class ApiV1ExceptionHandler {

    @ExceptionHandler
    ResponseEntity<ProblemDetail> problem(ApiProblemException failure) {
        return respond(failure.code(), failure.getMessage(), failure.properties());
    }

    /** 숫자 자리에 글자를 넣은 조회 조건. */
    @ExceptionHandler
    ResponseEntity<ProblemDetail> parameterType(MethodArgumentTypeMismatchException failure) {
        return respond(ApiErrorCode.VALIDATION_FAILED, "요청 값이 올바르지 않습니다.",
                Map.of("errors", Map.of(failure.getName(), "정수여야 합니다.")));
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> missingBody(HttpMessageNotReadableException failure) {
        return respond(ApiErrorCode.MALFORMED_REQUEST_BODY, "요청 본문이 비어 있거나 읽을 수 없습니다.", Map.of());
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> notAcceptable(HttpMediaTypeNotAcceptableException failure) {
        return respond(ApiErrorCode.VALIDATION_FAILED, "요청 값이 올바르지 않습니다.",
                Map.of("errors", Map.of("Accept", "application/json만 돌려줄 수 있습니다.")));
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> reservationInfrastructure(ResourceReservationInfrastructureException failure) {
        log.error("Reservation infrastructure failure: correlationId={}", TenantContext.getCorrelationId(), failure);
        return respond(ApiErrorCode.RESERVATION_INFRASTRUCTURE_UNAVAILABLE,
                "재고 서비스를 일시적으로 사용할 수 없습니다.", Map.of());
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ProblemDetail> database(RuntimeException failure) {
        log.error("Database failure: correlationId={}", TenantContext.getCorrelationId(), failure);
        return respond(ApiErrorCode.DATABASE_UNAVAILABLE, "데이터 서비스를 일시적으로 사용할 수 없습니다.", Map.of());
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> unexpected(Exception failure) {
        log.error("Unexpected v1 API failure: correlationId={}", TenantContext.getCorrelationId(), failure);
        return respond(ApiErrorCode.INTERNAL_ERROR, "요청 처리 중 예기치 않은 오류가 발생했습니다.", Map.of());
    }

    private ResponseEntity<ProblemDetail> respond(ApiErrorCode code, String detail, Map<String, ?> properties) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(code.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (code.status().value() == 503 && code.retryable()) {
            response.header(HttpHeaders.RETRY_AFTER, ApiProblemWriter.RETRY_AFTER_SECONDS);
        }
        return response.body(ApiProblems.of(code, detail, properties));
    }
}
