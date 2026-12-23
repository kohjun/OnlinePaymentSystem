package com.example.payment.infrastructure.util;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RateLimiterTest {

    private static final String CLIENT = "auction:EVT-1:CUST-1";

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
    private final RateLimiter limiter = new RateLimiter(redisTemplate);

    @Test
    void productionModeFailsClosedWhenRedisIsUnavailable() {
        configure(true);
        redisFails();

        assertFalse(limiter.allowRequest(CLIENT));
    }

    @Test
    void developmentModeCanUseLocalBucketWhenRedisIsUnavailable() {
        configure(false);
        redisFails();

        assertTrue(limiter.allowRequest(CLIENT));
    }

    @Test
    void globalAndClientLimitsAreCountedSeparately() {
        configure(true);
        redisCounts("ratelimit:global", 1000L);
        redisCounts("ratelimit:client:" + CLIENT, 120L);
        assertTrue(limiter.allowRequest(CLIENT));

        redisCounts("ratelimit:client:" + CLIENT, 121L);
        assertFalse(limiter.allowRequest(CLIENT));

        redisCounts("ratelimit:client:" + CLIENT, 1L);
        redisCounts("ratelimit:global", 1001L);
        assertFalse(limiter.allowRequest(CLIENT));
    }

    @Test
    void idleBucketsAreEvictedWithoutResettingAnExhaustedClient() {
        configure(false);
        redisFails();
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        at(start);
        assertTrue(limiter.allowRequest("idle"));
        for (int i = 0; i < 10; i++) {
            assertTrue(limiter.allowRequest(CLIENT));
        }
        assertFalse(limiter.allowRequest(CLIENT));

        // 1초에 2개씩 채워지므로 idle은 가득 찼고 CLIENT는 아직 2개뿐이다.
        at(start.plusSeconds(1));
        limiter.evictIdleBuckets();

        assertEquals(1, buckets().size());
        assertTrue(limiter.allowRequest(CLIENT));
        assertTrue(limiter.allowRequest(CLIENT));
        assertFalse(limiter.allowRequest(CLIENT));

        at(start.plus(Duration.ofMinutes(1)));
        limiter.evictIdleBuckets();
        assertTrue(buckets().isEmpty());
    }

    private Map<?, ?> buckets() {
        return (Map<?, ?>) ReflectionTestUtils.getField(limiter, "localBuckets");
    }

    private void at(Instant now) {
        ReflectionTestUtils.setField(limiter, "clock", Clock.fixed(now, ZoneOffset.UTC));
    }

    private void redisFails() {
        when(redisTemplate.execute(any(RedisScript.class), any(RedisSerializer.class), any(RedisSerializer.class),
                any(List.class), any(Object[].class))).thenThrow(new IllegalStateException("Redis unavailable"));
    }

    private void redisCounts(String key, long count) {
        when(redisTemplate.execute(any(RedisScript.class), any(RedisSerializer.class), any(RedisSerializer.class),
                eq(List.of(key)), any(Object[].class))).thenReturn(count);
    }

    private void configure(boolean failClosed) {
        ReflectionTestUtils.setField(limiter, "capacity", 10);
        ReflectionTestUtils.setField(limiter, "refillRate", 2);
        ReflectionTestUtils.setField(limiter, "clientWindowSeconds", 60L);
        ReflectionTestUtils.setField(limiter, "clientMaxRequests", 120L);
        ReflectionTestUtils.setField(limiter, "failClosed", failClosed);
    }
}
