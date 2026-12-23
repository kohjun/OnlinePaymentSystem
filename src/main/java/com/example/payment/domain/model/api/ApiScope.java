package com.example.payment.domain.model.api;

import java.util.Arrays;
import java.util.Optional;

/** v1 API 키의 권한. 값은 docs/api/v1/openapi.yaml의 표기와 같다. */
public enum ApiScope {
    SLOTS_READ("slots:read", true),
    CATALOG_WRITE("catalog:write", false),
    BOOKINGS_READ("bookings:read", true),
    BOOKINGS_WRITE("bookings:write", true),
    CANCELLATIONS_REQUEST("cancellations:request", true),
    CANCELLATIONS_APPROVE("cancellations:approve", false);

    private final String value;
    private final boolean agentAllowed;

    ApiScope(String value, boolean agentAllowed) {
        this.value = value;
        this.agentAllowed = agentAllowed;
    }

    public String value() {
        return value;
    }

    public boolean allowedFor(ApiKeyKind kind) {
        return kind == ApiKeyKind.SERVER || agentAllowed;
    }

    public static Optional<ApiScope> find(String value) {
        return Arrays.stream(values()).filter(scope -> scope.value.equals(value)).findFirst();
    }
}
