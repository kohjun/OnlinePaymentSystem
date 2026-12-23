package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.presentation.error.ApiProblems;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;

/** 컨트롤러까지 가지 못한 v1 요청에도 같은 문제 응답을 쓴다. */
@Component
@RequiredArgsConstructor
public class ApiProblemWriter {

    /** 일시적인 장애일 때 다시 시도하기까지 기다리라고 알려 주는 시간. */
    public static final String RETRY_AFTER_SECONDS = "5";

    private final JsonMapper jsonMapper;

    public void write(HttpServletResponse response, ApiErrorCode code, String detail, Map<String, ?> properties)
            throws IOException {
        response.setStatus(code.status().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (code == ApiErrorCode.AUTHENTICATION_REQUIRED) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        if (code.status().value() == HttpServletResponse.SC_SERVICE_UNAVAILABLE && code.retryable()) {
            response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        }
        response.getOutputStream().write(jsonMapper.writeValueAsBytes(ApiProblems.of(code, detail, properties)));
    }
}
