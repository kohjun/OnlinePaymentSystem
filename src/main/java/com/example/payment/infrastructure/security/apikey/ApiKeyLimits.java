package com.example.payment.infrastructure.security.apikey;

import com.example.payment.domain.model.api.ApiKeyKind;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** 키 하나에 적용하는 상한. 키의 종류에 따라 다르다. */
@Validated
@ConfigurationProperties(prefix = "app.api-key-limits")
public record ApiKeyLimits(@Valid @NotNull Limits server, @Valid @NotNull Limits agent) {

    /**
     * @param callsPerMinute REST 요청과 MCP 도구 호출을 합한 수
     * @param unpaidBookings 잡아 두고 아직 결제하지 않은 예약 수
     */
    public record Limits(@Min(1) int callsPerMinute, @Min(1) int unpaidBookings) {
    }

    Limits of(ApiKeyKind kind) {
        return switch (kind) {
            case SERVER -> server;
            case AGENT -> agent;
        };
    }
}
