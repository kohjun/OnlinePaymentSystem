package com.example.payment.presentation.controller.v1;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

final class Times {

    private Times() {
    }

    /** OffsetDateTime.toString()은 0초를 생략해 RFC 3339에 맞지 않는다. */
    static String format(Instant time, ZoneId zone) {
        return time != null ? DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atZone(zone)) : null;
    }
}
