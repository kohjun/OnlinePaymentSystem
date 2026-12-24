package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import com.example.payment.application.service.booking.PageCursor;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 요청 값을 읽으면서 잘못된 필드를 모은다. 하나씩 고쳐 가며 다시 보내지 않도록 모든 사유를 한 번에 돌려준다.
 * 잘못된 값 대신 null을 돌려주므로, 읽은 값은 {@link #throwIfAny()} 뒤에 쓴다.
 */
final class FieldErrors {

    private static final Pattern EXTERNAL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern RFC_3339 = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?(Z|[+-]\\d{2}:\\d{2})");
    private static final Pattern CUSTOMER_REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    private static final Pattern BOOKING_ID = Pattern.compile("bkg_[0-9A-Z]{26}");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9_.:-]{8,128}");
    private static final int MAX_CURSOR_LENGTH = 512;
    private static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("3000-01-01T00:00:00Z");

    private final Map<String, String> errors = new LinkedHashMap<>();

    void add(String field, String reason) {
        errors.putIfAbsent(field, reason);
    }

    void throwIfAny() {
        if (!errors.isEmpty()) {
            throw new ApiProblemException(ApiErrorCode.VALIDATION_FAILED, "요청 값이 올바르지 않습니다.",
                    Map.of("errors", errors));
        }
    }

    <T> T required(String field, T value) {
        if (value == null) {
            add(field, "필수 값입니다.");
        }
        return value;
    }

    String externalId(String field, String value) {
        if (value != null && !EXTERNAL_ID.matcher(value).matches()) {
            add(field, "영문자나 숫자로 시작하고 영문자, 숫자, _, -만 쓴 64자 이하의 값이어야 합니다.");
            return null;
        }
        return value;
    }

    String customerReference(String field, String value) {
        if (value != null && !CUSTOMER_REFERENCE.matcher(value).matches()) {
            add(field, "영문자나 숫자로 시작하고 영문자, 숫자, _, ., :, -만 쓴 128자 이하의 값이어야 합니다. "
                    + "이름, 전화번호, 이메일은 넣지 마세요.");
            return null;
        }
        return value;
    }

    String bookingId(String field, String value) {
        if (value != null && !BOOKING_ID.matcher(value).matches()) {
            add(field, "예약을 만들 때 받은 bookingId를 그대로 보내세요.");
            return null;
        }
        return value;
    }

    void idempotencyKey(String field, String value) {
        if (!IDEMPOTENCY_KEY.matcher(value).matches()) {
            add(field, "영문자, 숫자, _, ., :, -만 쓴 8자부터 128자까지의 값이어야 합니다.");
        }
    }

    <E extends Enum<E>> E choice(String field, String value, Class<E> type) {
        if (value == null) {
            return null;
        }
        for (E candidate : type.getEnumConstants()) {
            if (candidate.name().equals(value)) {
                return candidate;
            }
        }
        add(field, Arrays.stream(type.getEnumConstants()).map(Enum::name)
                .collect(Collectors.joining(", ", "", " 중 하나여야 합니다.")));
        return null;
    }

    /** @return 원 단위 금액 */
    Long krw(String field, Money value, long max) {
        if (!Money.KRW.equals(required(field + ".currency", value.currency()))) {
            add(field + ".currency", "KRW만 쓸 수 있습니다.");
        }
        return range(field + ".amount", required(field + ".amount", value.amount()), 0, max);
    }

    /** 커서는 불투명한 값이지만 누구나 고쳐 보낼 수 있으므로, 안에 든 시각과 식별자도 다른 입력처럼 검사한다. */
    PageCursor cursor(String field, String encoded) {
        if (encoded == null) {
            return null;
        }
        PageCursor decoded = encoded.length() > MAX_CURSOR_LENGTH ? null : PageCursor.decode(encoded)
                .filter(cursor -> EXTERNAL_ID.matcher(cursor.id()).matches() && isSupported(cursor.time()))
                .orElse(null);
        if (decoded == null) {
            add(field, "이전 응답의 nextCursor를 그대로 보내세요.");
        }
        return decoded;
    }

    private static boolean isSupported(Instant time) {
        return !time.isBefore(EARLIEST) && time.isBefore(LATEST);
    }

    String text(String field, String value, int maxLength) {
        if (value == null) {
            return null;
        }
        if (value.codePointCount(0, value.length()) > maxLength) {
            add(field, maxLength + "자까지 쓸 수 있습니다.");
            return null;
        }
        if (value.indexOf('\0') >= 0) {
            add(field, "쓸 수 없는 문자(U+0000)가 있습니다.");
            return null;
        }
        return value;
    }

    String nonBlankText(String field, String value, int maxLength) {
        if (value != null && value.isBlank()) {
            add(field, "빈 값은 쓸 수 없습니다.");
            return null;
        }
        return text(field, value, maxLength);
    }

    Integer range(String field, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            add(field, min + "부터 " + max + "까지의 정수여야 합니다.");
            return null;
        }
        return value;
    }

    Long range(String field, Long value, long min, long max) {
        if (value != null && (value < min || value > max)) {
            add(field, min + "부터 " + max + "까지의 정수여야 합니다.");
            return null;
        }
        return value;
    }

    Instant time(String field, String value) {
        if (value == null) {
            return null;
        }
        try {
            if (RFC_3339.matcher(value).matches()) {
                // DB가 보관하는 정밀도에 맞춰야 같은 요청을 다시 보냈을 때 달라진 값으로 보이지 않는다.
                Instant parsed = OffsetDateTime.parse(value).toInstant().truncatedTo(ChronoUnit.MICROS);
                if (isSupported(parsed)) {
                    return parsed;
                }
            }
        } catch (DateTimeException impossibleDate) {
            // 아래에서 형식 오류와 같이 알린다.
        }
        add(field, "오프셋을 포함한 2000~2999년의 시각이어야 합니다. 예: 2027-01-09T14:00:00+09:00"
                + (value.indexOf(' ') >= 0 ? " (주소에 넣을 때는 +를 %2B로 바꾸세요)" : ""));
        return null;
    }

    String timeZone(String field, String value) {
        if (value != null && !ZoneId.getAvailableZoneIds().contains(value)) {
            add(field, "IANA 시간대여야 합니다. 예: Asia/Seoul");
            return null;
        }
        return value;
    }
}
