package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 형식 검사를 통과한 정원제 예약 요청.
 *
 * @param expectedTotal 고객에게 안내한 총액. 대조하지 않으면 null
 */
public record BookingRequest(String slotId, int quantity, String customerReference, Long expectedTotal,
                             int holdMinutes) {

    /**
     * 같은 고객이 같은 시간에 이미 만든 예약이 이 요청으로 만들 예약과 같은가. 금액도 비교해야 고객에게 다른 금액을 안내한 채
     * 예약이 이어지지 않는다.
     */
    boolean describes(Booking existing) {
        return existing.getQuantity() == quantity
                && (expectedTotal == null || expectedTotal.equals(existing.getTotalPrice()));
    }

    /** 같은 멱등키로 온 요청이 같은 내용인지 비교할 값. 각 칸은 줄바꿈을 담을 수 없는 형식이라 섞이지 않는다. */
    String fingerprint() {
        String content = String.join("\n", slotId, String.valueOf(quantity), customerReference,
                String.valueOf(expectedTotal), String.valueOf(holdMinutes));
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java platform.", impossible);
        }
    }
}
