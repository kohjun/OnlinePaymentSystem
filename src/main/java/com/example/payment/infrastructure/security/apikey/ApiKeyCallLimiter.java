package com.example.payment.infrastructure.security.apikey;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import com.example.payment.infrastructure.util.RateLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/** API 키마다 1분 동안의 호출 수를 센다. 모든 서버가 Redis의 같은 숫자를 쓰고, 매분 0초에 새로 센다. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ApiKeyCallLimiter {

    /** 다시 부를 수 있을 때까지 남은 초. 계약의 Problem에 있는 필드다. */
    static final String RETRY_AFTER = "retryAfterSeconds";

    private static final long WINDOW_SECONDS = 60;
    /** Redis가 응답하지 않으면 이 시간 동안 세지 않는다. 그러지 않으면 모든 요청이 Redis의 제한 시간만큼 늦어진다. */
    private static final long PAUSE_SECONDS = 10;

    private final RateLimiter counters;

    private Clock clock = Clock.systemUTC();
    private volatile long pausedUntil;

    /**
     * 호출 한 번을 센다. 호출 수는 과부하를 막는 장치이므로 세지 못하면 통과시킨다. 결제 결과 조회는 Redis가 멈춰도
     * 계속돼야 한다.
     *
     * @throws ApiProblemException 이번 1분의 상한을 넘었을 때
     */
    public void count(ApiKeyPrincipal key) {
        long now = clock.instant().getEpochSecond();
        if (now < pausedUntil) {
            return;
        }
        long calls;
        try {
            calls = counters.countInWindow("ratelimit:api-key:" + key.apiKeyId() + ":" + now / WINDOW_SECONDS,
                    Duration.ofSeconds(WINDOW_SECONDS));
        } catch (RuntimeException unavailable) {
            pausedUntil = now + PAUSE_SECONDS;
            log.warn("API key calls are not limited for {} seconds: reason={}", PAUSE_SECONDS, unavailable.getMessage());
            return;
        }
        int limit = key.limits().callsPerMinute();
        if (calls <= limit) {
            return;
        }
        if (calls == limit + 1L) {
            log.warn("API key reached its call limit: apiKeyId={}, callsPerMinute={}", key.apiKeyId(), limit);
        }
        long wait = WINDOW_SECONDS - now % WINDOW_SECONDS;
        throw new ApiProblemException(ApiErrorCode.RATE_LIMITED,
                "이 키는 1분에 " + limit + "번까지 부를 수 있습니다. " + wait + "초 뒤에 다시 보내세요.",
                Map.of(RETRY_AFTER, wait));
    }
}
