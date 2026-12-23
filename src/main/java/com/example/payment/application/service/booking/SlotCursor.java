package com.example.payment.application.service.booking;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/** 직전 페이지의 마지막 시간. 그다음부터 이어 읽는다. */
public record SlotCursor(Instant startsAt, String slotId) {

    private static final String SEPARATOR = " ";

    public String encode() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((startsAt + SEPARATOR + slotId).getBytes(StandardCharsets.UTF_8));
    }

    public static Optional<SlotCursor> decode(String encoded) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split(SEPARATOR);
            return parts.length == 2
                    ? Optional.of(new SlotCursor(Instant.parse(parts[0]), parts[1]))
                    : Optional.empty();
        } catch (IllegalArgumentException | DateTimeException malformed) {
            return Optional.empty();
        }
    }
}
