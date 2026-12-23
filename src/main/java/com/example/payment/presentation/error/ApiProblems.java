package com.example.payment.presentation.error;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.infrastructure.tenancy.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import java.net.URI;
import java.util.Map;

/** 모든 문제 응답이 같은 필드를 갖도록 한곳에서 만든다. */
public final class ApiProblems {

    private ApiProblems() {
    }

    public static ProblemDetail of(HttpStatus status, String code, String detail, boolean retryable) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status,
                detail == null || detail.isBlank() ? status.getReasonPhrase() : detail);
        problem.setType(URI.create("https://api.everysale.local/problems/" + code.toLowerCase()));
        problem.setTitle(status.getReasonPhrase());
        problem.setProperty("code", code);
        problem.setProperty("correlationId", TenantContext.getCorrelationId());
        problem.setProperty("retryable", retryable);
        return problem;
    }

    public static ProblemDetail of(ApiErrorCode code, String detail, Map<String, ?> properties) {
        ProblemDetail problem = of(code.status(), code.name(), detail, code.retryable());
        properties.forEach(problem::setProperty);
        return problem;
    }
}
