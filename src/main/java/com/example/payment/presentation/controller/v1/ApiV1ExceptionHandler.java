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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** v1 컨트롤러의 오류를 계약에 있는 코드로만 돌려준다. 마켓 API의 오류 형식과 섞이지 않게 먼저 처리한다. */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackageClasses = ApiV1ExceptionHandler.class)
class ApiV1ExceptionHandler {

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

    /** 예약 관리 화면의 주소에서 로그인한 사람의 권한이 모자란 것. API 키로 부르는 주소에서는 나지 않는다. */
    @ExceptionHandler
    ResponseEntity<ProblemDetail> loginRefused(ResponseStatusException failure) {
        HttpStatus status = HttpStatus.valueOf(failure.getStatusCode().value());
        String code = status == HttpStatus.UNAUTHORIZED ? "AUTHENTICATION_REQUIRED" : "ACCESS_DENIED";
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(ApiProblems.of(status, code, failure.getReason(), false));
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> anyOther(Exception failure) {
        ApiProblemException problem = asProblem(failure);
        return respond(problem.code(), problem.getMessage(), problem.properties());
    }

    /** 서비스에서 난 오류를 계약에 있는 오류로 바꾼다. 예상하지 못한 오류의 내용은 기록만 하고 알리지 않는다. */
    static ApiProblemException asProblem(Exception failure) {
        if (failure instanceof ApiProblemException problem) {
            return problem;
        }
        if (failure instanceof ResourceReservationInfrastructureException) {
            log.error("Reservation infrastructure failure: correlationId={}", TenantContext.getCorrelationId(), failure);
            return new ApiProblemException(ApiErrorCode.RESERVATION_INFRASTRUCTURE_UNAVAILABLE,
                    "재고 서비스를 일시적으로 사용할 수 없습니다.");
        }
        if (failure instanceof DataAccessException || failure instanceof TransactionException) {
            log.error("Database failure: correlationId={}", TenantContext.getCorrelationId(), failure);
            return new ApiProblemException(ApiErrorCode.DATABASE_UNAVAILABLE,
                    "데이터 서비스를 일시적으로 사용할 수 없습니다.");
        }
        log.error("Unexpected v1 API failure: correlationId={}", TenantContext.getCorrelationId(), failure);
        return new ApiProblemException(ApiErrorCode.INTERNAL_ERROR, "요청 처리 중 예기치 않은 오류가 발생했습니다.");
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
