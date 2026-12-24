package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.infrastructure.util.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiKeyCallLimiterTest {

    private static final Instant MINUTE = Instant.parse("2027-01-09T05:00:00Z");
    private static final int LIMIT = 3;

    private final RateLimiter counters = mock(RateLimiter.class);
    private final ApiKeyCallLimiter calls = new ApiKeyCallLimiter(counters);
    private final Map<String, Long> counted = new HashMap<>();

    @BeforeEach
    void countInMemory() {
        when(counters.countInWindow(anyString(), any()))
                .thenAnswer(call -> counted.merge(call.getArgument(0), 1L, Long::sum));
        at(MINUTE);
    }

    @Test
    void refusedCallSaysWhenTheNextMinuteStarts() {
        at(MINUTE.plusSeconds(18));
        use("key-1", LIMIT);

        ApiProblemException limited = assertThrows(ApiProblemException.class, () -> calls.count(key("key-1")));
        assertEquals(ApiErrorCode.RATE_LIMITED, limited.code());
        assertEquals(Map.of("retryAfterSeconds", 42L), limited.properties());

        at(MINUTE.plusSeconds(59));
        limited = assertThrows(ApiProblemException.class, () -> calls.count(key("key-1")));
        assertEquals(Map.of("retryAfterSeconds", 1L), limited.properties());

        at(MINUTE.plusSeconds(60));
        use("key-1", LIMIT);
        assertThrows(ApiProblemException.class, () -> calls.count(key("key-1")));
    }

    @Test
    void keysAreCountedSeparately() {
        use("key-1", LIMIT);
        use("key-2", LIMIT);

        assertThrows(ApiProblemException.class, () -> calls.count(key("key-1")));
        assertThrows(ApiProblemException.class, () -> calls.count(key("key-2")));
    }

    /** 결제 결과 조회까지 막히면 안 되고, 요청마다 Redis를 기다려도 안 된다. */
    @Test
    void callsPassWithoutWaitingWhileRedisIsUnavailable() {
        doThrow(new QueryTimeoutException("Redis command timed out")).when(counters).countInWindow(anyString(), any());
        use("key-1", 2 * LIMIT);
        at(MINUTE.plusSeconds(9));
        use("key-1", 1);
        verify(counters, times(1)).countInWindow(anyString(), any());

        at(MINUTE.plusSeconds(10));
        use("key-1", 1);
        verify(counters, times(2)).countInWindow(anyString(), any());
    }

    private void use(String apiKeyId, int times) {
        for (int i = 0; i < times; i++) {
            assertDoesNotThrow(() -> calls.count(key(apiKeyId)));
        }
    }

    private ApiKeyPrincipal key(String apiKeyId) {
        return new ApiKeyPrincipal(apiKeyId, "tenant-1", ApiKeyKind.AGENT, Set.of(), new ApiKeyLimits.Limits(LIMIT, 1));
    }

    private void at(Instant now) {
        ReflectionTestUtils.setField(calls, "clock", Clock.fixed(now, ZoneOffset.UTC));
    }
}
