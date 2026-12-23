package com.example.payment.application.service.booking;

import java.time.Instant;

/**
 * 예약 가능한 시간 검색 조건.
 *
 * @param offeringId 없으면 모든 예약 상품
 * @param title      없으면 이름으로 거르지 않음
 * @param cursor     첫 페이지면 없음
 */
public record SlotQuery(
        String offeringId,
        String title,
        Instant from,
        Instant to,
        int minAvailable,
        SlotCursor cursor,
        int limit
) {
}
