package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.PageCursor;
import com.example.payment.application.service.booking.SlotQuery;

import java.time.Duration;
import java.time.Instant;

/** REST의 GET /slots와 MCP의 search_slots가 같은 기간 규칙으로 찾게 한다. */
final class SlotSearch {

    static final int MAX_QUERY_LENGTH = 100;
    static final int MAX_PARTY_SIZE = 100;
    private static final Duration DEFAULT_PERIOD = Duration.ofDays(30);
    private static final Duration MAX_PERIOD = Duration.ofDays(90);

    private SlotSearch() {
    }

    /** 이름이 같은 필드를 검사하고 조회 조건을 만든다. 이름이 다른 검색어와 인원은 부르는 쪽이 먼저 검사한다. */
    static SlotQuery query(FieldErrors errors, String offeringId, String text, String from, String to,
                           int minAvailable, String cursor, int limit) {
        errors.externalId("offeringId", offeringId);
        Instant start = from != null ? errors.time("from", from) : Instant.now();
        Instant end = to != null ? errors.time("to", to) : start != null ? start.plus(DEFAULT_PERIOD) : null;
        if (start != null && end != null && (end.isBefore(start) || end.isAfter(start.plus(MAX_PERIOD)))) {
            errors.add("to", "from보다 앞설 수 없고 from에서 90일까지 지정할 수 있습니다.");
        }
        PageCursor after = errors.cursor("cursor", cursor);
        errors.throwIfAny();
        return new SlotQuery(offeringId, text, start, end, minAvailable, after, limit);
    }
}
