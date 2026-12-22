package com.example.payment.application.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PayoutBusinessCalendarTest {

    private final PayoutBusinessCalendar calendar = new PayoutBusinessCalendar("");

    @ParameterizedTest
    @CsvSource({
            "2026-11-20,2026-11-20", // 금요일
            "2026-11-21,2026-11-23", // 주말
            "2026-12-25,2026-12-28", // 금요일 성탄절과 주말
            "2027-02-06,2027-02-10", // 주말, 설 연휴, 대체공휴일
            "2027-05-01,2027-05-04", // 노동절 대체공휴일
            "2027-07-17,2027-07-20", // 제헌절 대체공휴일
            "2027-12-25,2027-12-28"  // 토요일 성탄절의 대체공휴일
    })
    void movesToTheNextBankingDay(LocalDate wanted, LocalDate expected) {
        assertEquals(expected, calendar.firstBusinessDayOnOrAfter(wanted));
    }

    @Test
    void addsHolidaysAnnouncedAfterTheRelease() {
        PayoutBusinessCalendar extended = new PayoutBusinessCalendar("2027-08-17, 2027-12-31");

        assertTrue(calendar.isBusinessDay(LocalDate.of(2027, 8, 17)));
        assertFalse(extended.isBusinessDay(LocalDate.of(2027, 8, 17)));
        assertFalse(extended.isBusinessDay(LocalDate.of(2027, 12, 31)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025-12-31", "2031-01-01"})
    void stopsInsteadOfGuessingOutsideTheTable(LocalDate date) {
        var blocked = assertThrows(PayoutTransferBlockedException.class, () -> calendar.isBusinessDay(date));
        assertEquals("PAYOUT_CALENDAR_OUT_OF_RANGE", blocked.getCode());
    }
}
