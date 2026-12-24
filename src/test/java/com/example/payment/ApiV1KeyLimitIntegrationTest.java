package com.example.payment;

import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.apikey.ApiKeyCallLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 키 하나가 부를 수 있는 횟수와 잡아 둘 수 있는 결제 전 예약 수가 상한을 넘지 않아야 한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.api-key-limits.agent.calls-per-minute=20",
        "app.api-key-limits.agent.unpaid-bookings=3",
        "spring.data.redis.timeout=1000"
})
class ApiV1KeyLimitIntegrationTest extends ApiV1IntegrationTestSupport {

    private static final int CALLS = 20;
    private static final Instant MINUTE = Instant.parse("2027-01-09T05:00:00Z");

    @Autowired private ApiKeyCallLimiter calls;
    @Autowired private JsonMapper json;

    private String agent;

    @BeforeEach
    void registerSlots() {
        // 기본 클라이언트는 429를 받으면 Retry-After만큼 기다렸다가 스스로 다시 보낸다.
        rest.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        at(MINUTE.plusSeconds(18));
        agent = agentKey();
        assertEquals(201, putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        assertEquals(201, putSlot(server, SLOT, slot("pottery")).getStatusCode().value());
        assertEquals(201, putSlot(server, "free", with(slot("pottery"), "unitPrice",
                Map.of("amount", 0, "currency", "KRW"))).getStatusCode().value());
    }

    @AfterEach
    void restoreLimiter() {
        ReflectionTestUtils.setField(calls, "clock", Clock.systemUTC());
        ReflectionTestUtils.setField(calls, "pausedUntil", 0L);
    }

    // 결제 전 예약 수

    @Test
    void keyAtItsLimitCanBookAgainOnlyAfterAHoldEnds() {
        String first = id(book(agent, booking("cust-1", 1)));
        String second = id(book(agent, booking("cust-2", 1)));
        String third = id(book(agent, booking("cust-3", 1)));
        assertEquals(200, checkout(agent, second).getStatusCode().value());

        String idempotencyKey = newKey();
        var refused = book(agent, idempotencyKey, booking("cust-4", 1));
        assertProblem(refused, 409, "ACTIVE_BOOKING_LIMIT");
        assertEquals(false, refused.getBody().get("retryable"));
        assertEquals("WAIT", ((Map<?, ?>) refused.getBody().get("nextAction")).get("type"));
        assertStock(SLOT, 10, 7, 3);

        // 해제하면 거절됐던 요청을 같은 멱등키로 다시 보낼 수 있다.
        assertEquals(200, release(agent, first).getStatusCode().value());
        id(book(agent, idempotencyKey, booking("cust-4", 1)));
        assertProblem(book(agent, booking("cust-5", 1)), 409, "ACTIVE_BOOKING_LIMIT");

        // 기한이 지난 선점은 만료 작업이 돌기 전에도 세지 않는다.
        lapse(third);
        id(book(agent, bookingFree("cust-5")));
        assertStock(SLOT, 10, 7, 3);
        assertProblem(book(agent, booking("cust-6", 1)), 409, "ACTIVE_BOOKING_LIMIT");
    }

    @Test
    void repeatedRequestsAtTheLimitStillReturnTheirBooking() {
        Map<String, Object> request = booking("cust-1", 1);
        String idempotencyKey = newKey();
        String bookingId = id(book(agent, idempotencyKey, request));
        id(book(agent, booking("cust-2", 1)));
        id(book(agent, booking("cust-3", 1)));

        assertEquals(bookingId, id(book(agent, idempotencyKey, request)));
        assertProblem(book(agent, request), 409, "DUPLICATE_ACTIVE_BOOKING");
        assertEquals(bookingId, tool("create_booking", hold("cust-1")).get("bookingId"));
        assertEquals("ACTIVE_BOOKING_LIMIT", tool("create_booking", hold("cust-4")).get("code"));
    }

    @Test
    void confirmedBookingsAndOtherKeysDoNotCount() {
        for (int i = 1; i <= 4; i++) {
            String bookingId = id(book(agent, bookingFree("cust-" + i)));
            assertEquals("CONFIRMED", enterContact(page(checkout(agent, bookingId))).getBody().get("status"));
        }
        for (int i = 1; i <= 3; i++) {
            id(book(agent, booking("cust-" + i, 1)));
        }
        assertProblem(book(agent, booking("cust-4", 1)), 409, "ACTIVE_BOOKING_LIMIT");

        id(book(agentKey(), booking("cust-4", 1)));
        id(book(server, booking("cust-5", 1)));
    }

    @Test
    void simultaneousRequestsDoNotPassTheLimitTogether() throws Exception {
        var responses = together(12, i -> book(agent,
                i % 2 == 0 ? booking("cust-" + i, 1) : bookingFree("cust-" + i)));

        assertEquals(3, responses.stream().filter(response -> response.getStatusCode().value() == 201).count());
        responses.stream().filter(response -> response.getStatusCode().value() != 201)
                .forEach(response -> assertProblem(response, 409, "ACTIVE_BOOKING_LIMIT"));
        assertEquals(3, count("select count(*) from bookings where tenant_id = ?", tenant));
    }

    // 호출 수

    @Test
    void callsOverTheLimitAreRefusedUntilTheNextMinute() {
        // 권한이 없어 거절된 요청도 호출이다.
        assertProblem(get("/slots", agent), 403, "ACCESS_DENIED");
        useCalls(CALLS - 1);

        var refused = get("/bookings", agent);
        assertProblem(refused, 429, "RATE_LIMITED");
        assertEquals("42", refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertEquals(42, refused.getBody().get("retryAfterSeconds"));
        assertEquals(true, refused.getBody().get("retryable"));
        assertProblem(book(agent, booking("cust-1", 1)), 429, "RATE_LIMITED");
        assertStock(SLOT, 10, 10, 0);

        assertEquals(200, get("/bookings", agentKey()).getStatusCode().value());
        assertEquals(200, get("/bookings", server).getStatusCode().value());
        // 키가 틀린 요청은 상한과 관계없이 401이다.
        assertProblem(get("/bookings", "esk_agent_" + "0".repeat(43)), 401, "AUTHENTICATION_REQUIRED");

        at(MINUTE.plusSeconds(60));
        assertEquals(200, get("/bookings", agent).getStatusCode().value());
    }

    @Test
    void toolCallsShareTheLimitAndExplainTheRefusal() {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        useCalls(CALLS - 2);
        assertEquals("HELD", tool("get_booking", Map.of("bookingId", bookingId)).get("status"));

        Map<String, Object> refused = tool("get_booking", Map.of("bookingId", bookingId));
        assertEquals("RATE_LIMITED", refused.get("code"));
        assertEquals(true, refused.get("retryable"));
        assertEquals(42, refused.get("retryAfterSeconds"));
        assertProblem(get("/bookings/" + bookingId, agent), 429, "RATE_LIMITED");
        // 연결과 도구 목록은 세지 않는다. 막으면 에이전트 앱이 사유를 모른 채 연결을 끊는다.
        assertEquals(6, ((List<?>) mcp("tools/list", Map.of()).get("tools")).size());
    }

    @Test
    void serverKeysHaveTheirOwnLimits() {
        String other = key(tenant, ApiKeyKind.SERVER, Set.of(ApiScope.BOOKINGS_READ, ApiScope.BOOKINGS_WRITE));
        for (int i = 0; i < CALLS; i++) {
            assertEquals(200, get("/bookings", other).getStatusCode().value());
        }
        for (int i = 1; i <= 4; i++) {
            id(book(other, booking("cust-" + i, 1)));
        }
    }

    @Test
    void bookingsCanStillBeReadWhileRedisIsDown() {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertEquals("HELD", get("/bookings/" + bookingId, agent).getBody().get("status"));
            assertEquals("HELD", tool("get_booking", Map.of("bookingId", bookingId)).get("status"));
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
            await().atMost(Duration.ofSeconds(40)).ignoreExceptions()
                    .until(() -> redis.hasKey("inventory:" + productId(SLOT)));
        }
    }

    private void useCalls(int count) {
        for (int i = 0; i < count; i++) {
            assertEquals(200, get("/bookings", agent).getStatusCode().value());
        }
    }

    private Map<String, Object> bookingFree(String customerReference) {
        return with(booking(customerReference, 1), "slotId", "free");
    }

    private Map<String, Object> hold(String customerReference) {
        return Map.of("slotId", SLOT, "quantity", 1, "customerReference", customerReference,
                "expectedTotalAmount", 35000);
    }

    /** @return 도구의 결과. 실패하면 Problem이다. */
    private Map<String, Object> tool(String name, Map<String, Object> arguments) {
        Map<?, ?> result = mcp("tools/call", Map.of("name", name, "arguments", arguments));
        Map<String, Object> body = json.readValue((String) ((Map<?, ?>) ((List<?>) result.get("content")).get(0)).get("text"),
                Map.class);
        assertEquals(result.get("isError"), body.containsKey("code"), body::toString);
        return body;
    }

    private Map<?, ?> mcp(String method, Map<String, Object> params) {
        HttpHeaders headers = headers(agent);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
        ResponseEntity<Map> response = rest.exchange("/mcp", HttpMethod.POST, new HttpEntity<>(
                Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params), headers), Map.class);
        assertEquals(200, response.getStatusCode().value());
        assertNotNull(response.getBody().get("result"), () -> String.valueOf(response.getBody()));
        return (Map<?, ?>) response.getBody().get("result");
    }

    private void at(Instant now) {
        ReflectionTestUtils.setField(calls, "clock", Clock.fixed(now, ZoneOffset.UTC));
    }
}
