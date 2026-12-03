package com.example.payment.infrastructure.gateway;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class BankCodeRegistry {

    private static final Map<String, String> BANKS;

    static {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("004", "KB국민은행");
        map.put("088", "신한은행");
        map.put("020", "우리은행");
        map.put("081", "하나은행");
        map.put("003", "IBK기업은행");
        map.put("011", "NH농협은행");
        map.put("090", "카카오뱅크");
        map.put("089", "케이뱅크");
        map.put("092", "토스뱅크");
        map.put("023", "SC제일은행");
        map.put("032", "부산은행");
        map.put("039", "경남은행");
        map.put("034", "광주은행");
        map.put("031", "iM뱅크(대구)");
        map.put("071", "우체국");
        // Short 2-digit Toss v1 aliases
        map.put("04", "KB국민은행");
        map.put("06", "KB국민은행");
        map.put("88", "신한은행");
        map.put("20", "우리은행");
        map.put("81", "하나은행");
        map.put("03", "IBK기업은행");
        map.put("11", "NH농협은행");
        map.put("90", "카카오뱅크");
        map.put("89", "케이뱅크");
        map.put("92", "토스뱅크");
        map.put("71", "우체국");
        BANKS = Collections.unmodifiableMap(map);
    }

    private BankCodeRegistry() {
    }

    public static String resolveBankName(String bankCode, String fallback) {
        if (bankCode == null || bankCode.isBlank()) {
            return fallback;
        }
        String trimmed = bankCode.trim();
        return BANKS.getOrDefault(trimmed, fallback != null && !fallback.isBlank() ? fallback : trimmed);
    }
}
