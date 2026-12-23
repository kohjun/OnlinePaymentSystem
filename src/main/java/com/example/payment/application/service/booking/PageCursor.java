package com.example.payment.application.service.booking;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/** 직전 페이지의 마지막 항목. 목록은 (시각, 식별자) 순이며 그다음부터 이어 읽는다. */
public record PageCursor(Instant time, String id) {

    private static final String SEPARATOR = " ";

    public String encode() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((time + SEPARATOR + id).getBytes(StandardCharsets.UTF_8));
    }

    public static Optional<PageCursor> decode(String encoded) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split(SEPARATOR);
            return parts.length == 2
                    ? Optional.of(new PageCursor(Instant.parse(parts[0]), parts[1]))
                    : Optional.empty();
        } catch (IllegalArgumentException | DateTimeException malformed) {
            return Optional.empty();
        }
    }
}
