package com.example.payment.application.service.booking;

import java.util.Map;

/** v1 API가 정해진 오류 코드로 끝내는 요청. */
public class ApiProblemException extends RuntimeException {

    private final ApiErrorCode code;
    private final Map<String, Object> properties;

    public ApiProblemException(ApiErrorCode code, String detail) {
        this(code, detail, Map.of());
    }

    /** @param properties 문제 응답에 함께 넣을 필드. 이름은 계약의 Problem 스키마를 따른다. */
    public ApiProblemException(ApiErrorCode code, String detail, Map<String, Object> properties) {
        super(detail);
        this.code = code;
        this.properties = properties;
    }

    public ApiErrorCode code() {
        return code;
    }

    public Map<String, Object> properties() {
        return properties;
    }
}
