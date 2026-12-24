package com.example.payment;

import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.apikey.ApiKeyService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v1 API 통합 테스트의 공통 도구. 테스트마다 새 고객사와 키를 쓰므로 서로의 데이터를 보지 않는다. */
abstract class ApiV1IntegrationTestSupport extends TestcontainersIntegrationSupport {

    protected static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    protected static final String SLOT = "slot-1";

    @Autowired protected TestRestTemplate rest;
    @Autowired protected ApiKeyService apiKeys;
    @Autowired protected StringRedisTemplate redis;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired private JwtEncoder tokens;

    protected final String runId = UUID.randomUUID().toString().substring(0, 8);
    protected final String tenant = "tenant-a-" + runId;
    protected final String otherTenant = "tenant-b-" + runId;
    protected String server;
    protected String otherServer;

    @BeforeEach
    void issueServerKeys() {
        server = key(tenant, ApiKeyKind.SERVER, EnumSet.allOf(ApiScope.class));
        otherServer = key(otherTenant, ApiKeyKind.SERVER, EnumSet.allOf(ApiScope.class));
    }

    /** 모든 요청을 한꺼번에 보내고 보낸 순서대로 결과를 돌려준다. */
    protected <T> List<T> together(int count, IntFunction<T> request) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> pending = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                pending.add(executor.submit(() -> {
                    start.await();
                    return request.apply(index);
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> result : pending) {
                results.add(result.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    protected String key(String tenantId, ApiKeyKind kind, Set<ApiScope> scopes) {
        return apiKeys.issue(tenantId, "테스트 키", kind, scopes, null, "integration-test").secret();
    }

    protected String productId(String slotId) {
        return jdbc.queryForObject("select product_id from bookable_slots where tenant_id = ? and slot_id = ?",
                String.class, tenant, slotId);
    }

    protected void assertStock(String slotId, int total, int available, int reserved) {
        String productId = productId(slotId);
        Map<String, Object> database = jdbc.queryForMap(
                "select total_quantity, available_quantity, reserved_quantity from inventory where product_id = ?", productId);
        assertEquals(Map.of("total_quantity", total, "available_quantity", available, "reserved_quantity", reserved), database);
        assertEquals(Map.of("total", String.valueOf(total), "available", String.valueOf(available),
                "reserved", String.valueOf(reserved)), redis.opsForHash().entries("inventory:" + productId));
    }

    protected void assertProblem(ResponseEntity<Map> response, int status, String code) {
        assertEquals(status, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
        assertEquals(code, response.getBody().get("code"));
        assertTrue(MediaType.APPLICATION_PROBLEM_JSON.isCompatibleWith(response.getHeaders().getContentType()));
        assertTrue(response.getBody().keySet().containsAll(
                Set.of("type", "title", "status", "code", "detail", "retryable", "correlationId")));
        assertEquals(response.getHeaders().getFirst("X-Correlation-Id"), response.getBody().get("correlationId"));
    }

    protected void assertInvalid(ResponseEntity<Map> response, String field) {
        assertProblem(response, 400, "VALIDATION_FAILED");
        assertEquals(Set.of(field), ((Map<?, ?>) response.getBody().get("errors")).keySet());
    }

    protected int count(String sql, Object... arguments) {
        return jdbc.queryForObject(sql, Integer.class, arguments);
    }

    protected Map<String, Object> slot(String offeringId) {
        return at(new HashMap<>(Map.of("offeringId", offeringId, "timeZone", "Asia/Seoul", "seating", "GENERAL",
                        "capacity", 10, "unitPrice", Map.of("amount", 35000, "currency", "KRW"))),
                OffsetDateTime.now(SEOUL).plusDays(5).truncatedTo(ChronoUnit.DAYS));
    }

    protected Map<String, Object> at(Map<String, Object> slot, OffsetDateTime start) {
        Map<String, Object> moved = with(slot, "startsAt", format(start));
        moved.put("endsAt", format(start.plusHours(2)));
        return moved;
    }

    protected Map<String, Object> with(Map<String, Object> slot, String field, Object value) {
        Map<String, Object> changed = new HashMap<>(slot);
        changed.put(field, value);
        return changed;
    }

    protected String format(OffsetDateTime time) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.truncatedTo(ChronoUnit.SECONDS));
    }

    protected String utc(OffsetDateTime time) {
        return time.toInstant().toString();
    }

    protected ResponseEntity<Map> putOffering(String key, String offeringId, String title) {
        return call(HttpMethod.PUT, "/offerings/" + offeringId, key, Map.of("title", title));
    }

    protected ResponseEntity<Map> putSlot(String key, String slotId, Map<String, Object> slot) {
        return call(HttpMethod.PUT, "/slots/" + slotId, key, slot);
    }

    protected String agentKey() {
        return key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.BOOKINGS_READ, ApiScope.BOOKINGS_WRITE));
    }

    protected Map<String, Object> booking(String customerReference, int quantity) {
        return Map.of("slotId", SLOT, "quantity", quantity, "customer", Map.of("reference", customerReference));
    }

    protected String newKey() {
        return UUID.randomUUID().toString();
    }

    protected ResponseEntity<Map> book(String key, Map<String, Object> body) {
        return book(key, newKey(), body);
    }

    protected ResponseEntity<Map> book(String key, String idempotencyKey, Map<String, Object> body) {
        HttpHeaders headers = headers(key);
        headers.set("Idempotency-Key", idempotencyKey);
        return rest.exchange("/api/v1/bookings", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    protected ResponseEntity<Map> checkout(String key, String bookingId) {
        return call(HttpMethod.POST, "/bookings/" + bookingId + "/checkout", key, null);
    }

    protected ResponseEntity<Map> release(String key, String bookingId) {
        return call(HttpMethod.POST, "/bookings/" + bookingId + "/release", key, null);
    }

    /** @return 새로 만든 예약의 번호 */
    protected String id(ResponseEntity<Map> response) {
        assertEquals(201, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
        return (String) response.getBody().get("bookingId");
    }

    /** @return 결제 페이지 주소의 경로. 예: /pay/Zk3v... */
    protected String page(ResponseEntity<Map> checkout) {
        assertEquals(200, checkout.getStatusCode().value(), () -> String.valueOf(checkout.getBody()));
        return java.net.URI.create((String) ((Map<?, ?>) checkout.getBody().get("checkout")).get("url")).getPath();
    }

    /** 결제 페이지처럼 로그인 정보 없이 부른다. */
    protected ResponseEntity<Map> onPage(HttpMethod method, String path, Object body) {
        return rest.exchange(path, method, json(null, body), Map.class);
    }

    protected ResponseEntity<Map> enterContact(String page) {
        return onPage(HttpMethod.POST, page + "/contact", Map.of("name", "김고객", "phone", "010-1234-5678"));
    }

    protected Instant time(Map<String, Object> booking, String field) {
        return OffsetDateTime.parse((String) booking.get(field)).toInstant();
    }

    /** 한 시간 전에 만들어 1분 전에 기한이 지난 예약으로 바꾼다. */
    protected Instant lapse(String bookingId) {
        jdbc.update("""
                update bookings set created_at = now() - interval '1 hour', updated_at = now() - interval '1 hour',
                    expires_at = date_trunc('second', now()) - interval '1 minute' where booking_id = ?
                """, bookingId);
        return jdbc.queryForObject("select expires_at from bookings where booking_id = ?", OffsetDateTime.class, bookingId)
                .toInstant();
    }

    /** 결제 결과가 나올 때까지 기다린다. */
    protected Map<String, Object> awaitPaymentEnd(String key, String bookingId, String expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (true) {
            Map<String, Object> booking = get("/bookings/" + bookingId, key).getBody();
            if (!"PAYMENT_PROCESSING".equals(booking.get("status")) || System.nanoTime() > deadline) {
                assertEquals(expected, booking.get("status"));
                return booking;
            }
            Thread.sleep(200);
        }
    }

    protected ResponseEntity<Map> get(String path, String key) {
        return call(HttpMethod.GET, path, key, null);
    }

    protected ResponseEntity<Map> call(HttpMethod method, String path, String key, Object body) {
        // 한글은 직접 인코딩해야 한다. 그대로 두면 물음표로 바뀌어 전송된다.
        String address = java.net.URI.create(rest.getRootUri() + "/api/v1" + path.replace(" ", "%20")).toASCIIString();
        return rest.exchange(java.net.URI.create(address), method, json(key, body), Map.class);
    }

    protected ResponseEntity<Object> admin(HttpMethod method, String path, String tenantId, String role, Object body) {
        return rest.exchange("/api/admin/api-keys" + path, method,
                new HttpEntity<>(body, signedInHeaders(tenantId, role)), Object.class);
    }

    /** 화면에 로그인한 사람의 요청 */
    protected HttpHeaders signedInHeaders(String tenantId, String role) {
        HttpHeaders headers = headers(null);
        headers.set("X-Tenant-Id", tenantId);
        headers.set("X-EverySale-Roles", role);
        return headers;
    }

    /**
     * 로그인 서비스가 발급한 것과 같은 모양의 토큰. 목 인증은 헤더를 그대로 믿으므로 고객사 확인을 시험할 수 없다.
     *
     * @param roles 쉼표로 나눈 역할
     */
    protected String token(String roles, String tenantId) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject("USER-" + runId)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).claim("roles", List.of(roles.split(",")));
        if (tenantId != null) {
            claims.claim("tenant_id", tenantId);
        }
        return tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
    }

    protected HttpEntity<Object> json(String key, Object body) {
        return new HttpEntity<>(body, headers(key));
    }

    protected HttpHeaders headers(String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.setBearerAuth(key);
        }
        return headers;
    }
}
