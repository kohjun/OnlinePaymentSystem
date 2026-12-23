package com.example.payment.application.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 지급일로 쓸 수 있는 한국 은행 영업일. 토스는 과거 날짜·주말·공휴일을 거절한다.
 *
 * 2026~2027년은 월력요항으로 확정된 날이고, 2028년부터는 현행 공휴일 규정으로 계산한 날이다.
 * 임시공휴일처럼 나중에 정해지는 날은 app.payout.transfer.extra-holidays로 더한다.
 * 표에 없는 해는 추측하지 않고 송금을 멈춘다.
 */
@Component
public class PayoutBusinessCalendar {

    /** 서버 시간대는 UTC로 고정되어 있어 지급일은 항상 이 시간대로 계산해야 한다. */
    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private static final LocalDate FIRST_COVERED_DATE = LocalDate.of(2026, 1, 1);
    static final LocalDate LAST_COVERED_DATE = LocalDate.of(2030, 12, 31);

    // 주말과 겹치는 공휴일은 어차피 영업일이 아니므로 평일만 적는다.
    private static final String WEEKDAY_HOLIDAYS = """
            2026-01-01 2026-02-16 2026-02-17 2026-02-18 2026-03-02 2026-05-01 2026-05-05 2026-05-25
            2026-06-03 2026-07-17 2026-08-17 2026-09-24 2026-09-25 2026-10-05 2026-10-09 2026-12-25
            2027-01-01 2027-02-08 2027-02-09 2027-03-01 2027-05-03 2027-05-05 2027-05-13 2027-07-19
            2027-08-16 2027-09-14 2027-09-15 2027-09-16 2027-10-04 2027-10-11 2027-12-27
            2028-01-26 2028-01-27 2028-01-28 2028-03-01 2028-04-12 2028-05-01 2028-05-02 2028-05-05
            2028-06-06 2028-07-17 2028-08-15 2028-10-02 2028-10-03 2028-10-04 2028-10-05 2028-10-09
            2028-12-25
            2029-01-01 2029-02-12 2029-02-13 2029-02-14 2029-03-01 2029-05-01 2029-05-07 2029-05-21
            2029-06-06 2029-07-17 2029-08-15 2029-09-21 2029-09-24 2029-10-03 2029-10-09 2029-12-25
            2030-01-01 2030-02-04 2030-02-05 2030-03-01 2030-03-27 2030-05-01 2030-05-06 2030-05-09
            2030-06-06 2030-06-12 2030-07-17 2030-08-15 2030-09-11 2030-09-12 2030-09-13 2030-10-03
            2030-10-09 2030-12-25
            """;

    private final Set<LocalDate> holidays;

    public PayoutBusinessCalendar(@Value("${app.payout.transfer.extra-holidays:}") String extraHolidays) {
        this.holidays = new HashSet<>(parse(WEEKDAY_HOLIDAYS));
        this.holidays.addAll(parse(extraHolidays));
    }

    public LocalDate firstBusinessDayOnOrAfter(LocalDate date) {
        LocalDate candidate = date;
        while (!isBusinessDay(candidate)) {
            candidate = candidate.plusDays(1);
        }
        return candidate;
    }

    public boolean isBusinessDay(LocalDate date) {
        if (date.isBefore(FIRST_COVERED_DATE) || date.isAfter(LAST_COVERED_DATE)) {
            throw new PayoutTransferBlockedException("PAYOUT_CALENDAR_OUT_OF_RANGE",
                    "영업일 표에 없는 날짜라 지급일을 정할 수 없습니다: " + date);
        }
        return date.getDayOfWeek() != DayOfWeek.SATURDAY
                && date.getDayOfWeek() != DayOfWeek.SUNDAY
                && !holidays.contains(date);
    }

    private static Set<LocalDate> parse(String dates) {
        Set<LocalDate> parsed = new HashSet<>();
        if (dates != null) {
            Arrays.stream(dates.split("[\\s,]+"))
                    .filter(value -> !value.isBlank())
                    .map(LocalDate::parse)
                    .forEach(parsed::add);
        }
        return parsed;
    }
}
