package com.example.payment;

import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v1 5단계: 에이전트가 MCP 도구만으로 검색부터 확정까지 진행하고, 같은 도구를 되풀이해 불러도 예약은 하나여야 한다.
 * 공식 SDK의 클라이언트로 실제 주소를 부른다. 토스만 가짜 서버다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.recovery.fixed-delay-ms=86400000",
        "app.temporal.task-queue=api-v1-mcp"
})
class ApiV1McpIntegrationTest extends ApiV1IntegrationTestSupport {

    private static final String CURRENT = "2026-07-28";
    private static final int TOTAL = 70000;

    @DynamicPropertySource
    static void commerce(DynamicPropertyRegistry registry) {
        FullCommerceTestcontainersSupport.registerCommerceProperties(registry);
    }

    @AfterAll
    static void stopToss() {
        FullCommerceTestcontainersSupport.stopTossStub();
    }

    @Autowired private JsonMapper json;

    private String agent;

    /** 도구의 결과. 실패하면 body가 Problem이다. */
    private record Outcome(boolean failed, Map<String, Object> body) {
    }

    @BeforeEach
    void openSlot() {
        FullCommerceTestcontainersSupport.resetTossStub();
        agent = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.SLOTS_READ, ApiScope.BOOKINGS_READ,
                ApiScope.BOOKINGS_WRITE, ApiScope.CANCELLATIONS_REQUEST));
        assertEquals(201, putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        assertEquals(201, putSlot(server, SLOT, with(slot("pottery"), "refundableUntil",
                format(OffsetDateTime.now(SEOUL).plusDays(4)))).getStatusCode().value());
    }

    @Test
    void agentGoesFromSearchToConfirmationAndRepeatedCallsKeepOneBooking() throws Exception {
        Map<String, Object> found = ok(call(agent, "search_slots", Map.of("query", "도자기", "partySize", 2)));
        assertEquals(get("/slots?q=도자기&minAvailable=2", server).getBody(), found);
        Map<?, ?> slot = (Map<?, ?>) ((List<?>) found.get("items")).get(0);
        assertEquals(35000, ((Map<?, ?>) slot.get("unitPrice")).get("amount"));

        Map<String, Object> held = ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL)));
        String bookingId = (String) held.get("bookingId");
        assertEquals("HELD", held.get("status"));
        assertEquals(held, ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))));

        Map<String, Object> awaiting = ok(call(agent, "create_checkout_link", Map.of("bookingId", bookingId)));
        assertEquals("AWAITING_PAYMENT", awaiting.get("status"));
        assertEquals(awaiting, ok(call(agent, "create_checkout_link", Map.of("bookingId", bookingId))));
        // 결제를 기다리는 동안 처음 요청을 다시 보내도 새 예약이 아니라 지금 상태를 돌려준다.
        assertEquals(awaiting, ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))));
        assertEquals(1, bookingCount());
        assertStock(SLOT, 10, 8, 2);

        payOnPage(awaiting);
        Map<String, Object> confirmed = awaitPaymentEnd(agent, bookingId, "CONFIRMED");
        assertEquals(confirmed, ok(call(agent, "get_booking", Map.of("bookingId", bookingId))));
        // 확정된 뒤의 같은 요청은 되풀이가 아니라 또 하나의 예약이다.
        String another = (String) ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))).get("bookingId");
        assertNotEquals(bookingId, another);
        ok(call(agent, "release_booking", Map.of("bookingId", another)));

        Map<String, Object> cancel = Map.of("bookingId", bookingId, "expectedRefundAmount", TOTAL, "reason", "일정 변경");
        Map<String, Object> requested = ok(call(agent, "request_cancellation", cancel));
        assertEquals("CONFIRMED", requested.get("status"));
        assertEquals("AWAITING_APPROVAL", ((Map<?, ?>) requested.get("cancellation")).get("status"));
        assertEquals(requested, ok(call(agent, "request_cancellation", cancel)));
        assertEquals(0, FullCommerceTestcontainersSupport.TOSS_CANCEL_CALLS.get());

        call(HttpMethod.POST, "/bookings/" + bookingId + "/cancellation/approve", server, null);
        assertEquals("CANCELLED", ok(call(agent, "get_booking", Map.of("bookingId", bookingId))).get("status"));
        assertEquals(1, FullCommerceTestcontainersSupport.TOSS_CANCEL_CALLS.get());
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void noKeyCanStartARefundThroughTheTools() throws Exception {
        String bookingId = (String) ok(call(server, "create_booking", hold("cust-1", 2, TOTAL))).get("bookingId");
        payOnPage(ok(call(server, "create_checkout_link", Map.of("bookingId", bookingId))));
        awaitPaymentEnd(server, bookingId, "CONFIRMED");
        Map<String, Object> cancel = Map.of("bookingId", bookingId, "expectedRefundAmount", TOTAL);

        // 승인할 수 있는 키라도 기한이 지나면 도구로는 취소를 요청하지 못한다.
        jdbc.update("update bookings set refundable_until = now() - interval '1 second' where booking_id = ?", bookingId);
        assertProblem(call(server, "request_cancellation", cancel), "CANCELLATION_WINDOW_CLOSED");
        jdbc.update("update bookings set refundable_until = now() + interval '1 day' where booking_id = ?", bookingId);

        Map<String, Object> requested = ok(call(server, "request_cancellation", cancel));
        assertEquals("AWAITING_APPROVAL", ((Map<?, ?>) requested.get("cancellation")).get("status"));
        assertEquals(requested, ok(call(server, "request_cancellation", cancel)));
        assertEquals("CONFIRMED", requested.get("status"));
        assertEquals(0, FullCommerceTestcontainersSupport.TOSS_CANCEL_CALLS.get());
    }

    @Test
    void clientsReceiveTheDocumentedToolsAndInstructions() throws Exception {
        List<Map<String, Object>> documented = (List<Map<String, Object>>) parsed(
                Files.readString(Path.of("docs/api/v1/mcp-tools.json"))).get("tools");
        documented.forEach(tool -> tool.remove("_meta"));
        var client = client(agent);

        assertEquals(List.of(CURRENT), client.discover().supportedVersions());
        assertEquals(documented, parsed(json(client.listTools().list())).get("tools"));
        String instructions = client.discover().instructions();
        assertTrue(instructions.contains("search_slots, create_booking, create_checkout_link, then get_booking"));
        try (McpSyncClient earlier = earlierClient(agent)) {
            assertEquals(instructions, earlier.initialize().instructions());
            assertEquals(documented, parsed(json(earlier.listTools())).get("tools"));
        }
    }

    @Test
    void clientsOnTheEarlierProtocolGetTheSameToolsAndResults() {
        try (McpSyncClient client = earlierClient(agent)) {
            assertEquals("2025-11-25", client.initialize().protocolVersion());

            assertEquals(ok(call(agent, "search_slots", Map.of())), ok(call(client, "search_slots", Map.of())));
            Map<String, Object> held = ok(call(client, "create_booking", hold("cust-1", 2, TOTAL)));
            // 규격이 달라도 같은 예약을 이어서 쓴다.
            assertEquals(held, ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))));
            assertEquals(held, ok(call(client, "create_booking", hold("cust-1", 2, TOTAL))));
            assertProblem(call(client, "create_booking", hold("cust-2", 2, TOTAL + 1)), "PRICE_CHANGED");

            Map<String, Object> bookingId = Map.of("bookingId", held.get("bookingId"));
            assertEquals("RELEASED", ok(call(client, "release_booking", bookingId)).get("status"));
            assertEquals("RELEASED", ok(call(client, "release_booking", bookingId)).get("status"));
        }
        assertEquals(1, bookingCount());
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void simultaneousRepeatsShareOneBooking() throws Exception {
        List<Outcome> outcomes = together(8, index -> call(agent, "create_booking", hold("cust-1", 2, TOTAL)));

        Set<Object> bookingIds = new HashSet<>();
        outcomes.forEach(outcome -> bookingIds.add(ok(outcome).get("bookingId")));
        assertEquals(1, bookingIds.size());
        assertEquals(1, bookingCount());
        assertStock(SLOT, 10, 8, 2);
    }

    @Test
    void differentRequestForTheSameCustomerIsAnErrorNotAnotherBooking() {
        String bookingId = (String) ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))).get("bookingId");

        Map<String, Object> more = assertProblem(call(agent, "create_booking", hold("cust-1", 3, 105000)),
                "DUPLICATE_ACTIVE_BOOKING");
        assertEquals(bookingId, more.get("existingBookingId"));

        // 가격이 바뀌어도 처음 요청을 되풀이하면 잡아 둔 금액의 예약을 돌려준다. 새 금액으로 안내했다면 같은 요청이 아니다.
        assertEquals(200, putSlot(server, SLOT, with(slot("pottery"), "unitPrice", Map.of("amount", 40000, "currency", "KRW")))
                .getStatusCode().value());
        assertEquals(TOTAL, ((Map<?, ?>) ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))).get("totalPrice"))
                .get("amount"));
        assertProblem(call(agent, "create_booking", hold("cust-1", 2, 80000)), "DUPLICATE_ACTIVE_BOOKING");
        assertProblem(call(agent, "create_booking", hold("cust-2", 2, TOTAL)), "PRICE_CHANGED");

        // 다른 에이전트가 잡은 예약은 내용이 같아도 돌려주지 않고 번호도 알려주지 않는다.
        assertNull(assertProblem(call(agentKey(), "create_booking", hold("cust-1", 2, TOTAL)), "DUPLICATE_ACTIVE_BOOKING")
                .get("existingBookingId"));
        // REST는 그대로 오류로 답한다.
        assertProblem(book(agent, booking("cust-1", 2)), 409, "DUPLICATE_ACTIVE_BOOKING");
        assertEquals(1, bookingCount());
    }

    @Test
    void repeatingWithALongerHoldDoesNotExtendIt() {
        Map<String, Object> held = ok(call(agent, "create_booking", with(hold("cust-1", 2, TOTAL), "holdMinutes", 5)));
        OffsetDateTime expiresAt = OffsetDateTime.parse((String) held.get("expiresAt"));
        assertFalse(expiresAt.isAfter(OffsetDateTime.now().plusMinutes(5)));

        assertEquals(held, ok(call(agent, "create_booking", with(hold("cust-1", 2, TOTAL), "holdMinutes", 30))));
    }

    @Test
    void endedHoldIsNotReturnedAgain() {
        String expired = (String) ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))).get("bookingId");
        lapse(expired);

        String released = (String) ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))).get("bookingId");
        assertNotEquals(expired, released);
        assertEquals("EXPIRED", ok(call(agent, "get_booking", Map.of("bookingId", expired))).get("status"));
        ok(call(agent, "release_booking", Map.of("bookingId", released)));

        assertNotEquals(released, ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL))).get("bookingId"));
        assertStock(SLOT, 10, 8, 2);
    }

    @Test
    void keysReachOnlyWhatTheyMaySee() throws Exception {
        Map<String, Object> held = ok(call(agent, "create_booking", hold("cust-1", 2, TOTAL)));
        Map<String, Object> bookingId = Map.of("bookingId", held.get("bookingId"));
        Map<String, Object> cancel = Map.of("bookingId", held.get("bookingId"), "expectedRefundAmount", TOTAL);
        String stranger = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.BOOKINGS_READ, ApiScope.BOOKINGS_WRITE,
                ApiScope.CANCELLATIONS_REQUEST));

        for (String key : List.of(stranger, otherServer)) {
            assertProblem(call(key, "get_booking", bookingId), "BOOKING_NOT_FOUND");
            assertProblem(call(key, "create_checkout_link", bookingId), "BOOKING_NOT_FOUND");
            assertProblem(call(key, "release_booking", bookingId), "BOOKING_NOT_FOUND");
            assertProblem(call(key, "request_cancellation", cancel), "BOOKING_NOT_FOUND");
        }
        assertEquals("slots:read", assertProblem(call(stranger, "search_slots", Map.of()), "ACCESS_DENIED")
                .get("requiredScope"));
        assertProblem(call(otherServer, "search_slots", Map.of("slotId", SLOT)), "SLOT_NOT_FOUND");
        assertEquals(List.of(), ok(call(otherServer, "search_slots", Map.of())).get("items"));
        assertEquals("HELD", ok(call(agent, "get_booking", bookingId)).get("status"));

        // 고객의 이름과 연락처는 사업자 서버의 키에만 보인다.
        enterContact(page(checkout(agent, (String) held.get("bookingId"))));
        assertEquals(Map.of("reference", "cust-1"), ok(call(agent, "get_booking", bookingId)).get("customer"));
        assertEquals(Map.of("reference", "cust-1", "name", "김고객", "phone", "010-1234-5678"),
                ok(call(server, "get_booking", bookingId)).get("customer"));
    }

    @Test
    void searchReturnsTheRestStructure() {
        for (int day = 6; day < 27; day++) {
            putSlot(server, "extra-" + day, at(slot("pottery"), OffsetDateTime.now(SEOUL).plusDays(day)));
        }

        Map<String, Object> first = ok(call(agent, "search_slots", Map.of("offeringId", "pottery")));
        assertEquals(get("/slots?offeringId=pottery", server).getBody(), first);
        Map<String, Object> second = ok(call(agent, "search_slots",
                Map.of("offeringId", "pottery", "cursor", first.get("nextCursor"))));
        List<Object> slots = new ArrayList<>((List<?>) first.get("items"));
        slots.addAll((List<?>) second.get("items"));
        assertEquals(22, new HashSet<>(slots).size());

        assertEquals(Map.of("items", List.of(get("/slots/" + SLOT, server).getBody())),
                ok(call(agent, "search_slots", Map.of("slotId", SLOT, "partySize", 50))));
        assertEquals(List.of(), ok(call(agent, "search_slots", Map.of("partySize", 11))).get("items"));
    }

    @Test
    void onlyApiKeysOpenTheAddress() {
        for (String key : new String[]{null, "not-a-key"}) {
            ResponseEntity<Map> refused = send(key, Map.of(), listTools());
            assertProblem(refused, 401, "AUTHENTICATION_REQUIRED");
            assertEquals("Bearer", refused.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE));
        }
        // 고객사 헤더로 다른 고객사를 고를 수 없다.
        ResponseEntity<Map> response = send(otherServer, Map.of("X-Tenant-Id", tenant, "Mcp-Method", "tools/call",
                "Mcp-Name", "search_slots"), request("tools/call", Map.of("name", "search_slots", "arguments", Map.of())));
        assertEquals(200, response.getStatusCode().value());
        assertNull(response.getHeaders().getFirst("X-Tenant-Id"));
        assertFalse(json(response.getBody()).contains("pottery"));
    }

    @Test
    void requestsOutsideTheProtocolAreRefused() {
        assertEquals(200, send(agent, Map.of(), listTools()).getStatusCode().value());
        // 키를 가진 브라우저 화면이 아니라 서버끼리만 부른다.
        assertEquals(403, send(agent, Map.of("Origin", "https://evil.example"), listTools()).getStatusCode().value());
        assertEquals(403, send(agent, Map.of("Origin", "https://evil.example", "MCP-Protocol-Version", "2025-11-25"),
                listTools()).getStatusCode().value());
        assertEquals(413, send(agent, Map.of(), listTools() + " ".repeat(64 * 1024)).getStatusCode().value());
        assertEquals(405, rest.exchange("/mcp", HttpMethod.GET, new HttpEntity<>(headers(agent)), Map.class)
                .getStatusCode().value());
        assertEquals(405, rest.exchange("/mcp", HttpMethod.DELETE, new HttpEntity<>(headers(agent)), Map.class)
                .getStatusCode().value());

        ResponseEntity<Map> future = send(agent, Map.of("MCP-Protocol-Version", "2099-01-01"),
                listTools().replace(CURRENT, "2099-01-01"));
        assertEquals(400, future.getStatusCode().value());
        assertEquals(List.of(CURRENT), ((Map<?, ?>) ((Map<?, ?>) future.getBody().get("error")).get("data")).get("supported"));

        ResponseEntity<Map> unknown = send(agent, Map.of("Mcp-Method", "tools/call", "Mcp-Name", "approve_cancellation"),
                request("tools/call", Map.of("name", "approve_cancellation", "arguments", Map.of())));
        assertEquals(-32602, ((Map<?, ?>) unknown.getBody().get("error")).get("code"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025-03-26", "2025-06-18", "2025-11-25"})
    void earlierVersionsAreAcceptedAsAsked(String version) {
        ResponseEntity<Map> response = sendEarlier(Map.of(), json(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
                "params", Map.of("protocolVersion", version, "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test", "version", "1")))));

        assertEquals(version, ((Map<?, ?>) response.getBody().get("result")).get("protocolVersion"));
        assertEquals(202, sendEarlier(Map.of("MCP-Protocol-Version", version),
                json(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))).getStatusCode().value());
        assertEquals(6, ((List<?>) ((Map<?, ?>) sendEarlier(Map.of("MCP-Protocol-Version", version),
                json(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list"))).getBody().get("result")).get("tools")).size());
    }

    /** 공식 SDK의 이전 규격 서버는 이런 요청에 호출 스택과 내부 클래스 이름을 답한다. */
    @Test
    void malformedRequestsOnTheEarlierProtocolRevealNothingInternal() {
        for (Map<String, Object> malformed : List.<Map<String, Object>>of(
                Map.of("method", "tools/call", "params", Map.of("name", "get_booking", "arguments", "{\"bookingId\":\"1\"}")),
                Map.of("method", "tools/call"),
                Map.of("method", "initialize", "params", Map.of("protocolVersion", "2025-11-25", "clientInfo", "my-agent")),
                Map.of("method", "initialize"))) {
            ResponseEntity<Map> response = sendEarlier(Map.of(), json(with(with(malformed, "jsonrpc", "2.0"), "id", 7)));
            assertEquals(200, response.getStatusCode().value());
            assertEquals(Map.of("jsonrpc", "2.0", "id", 7, "error", Map.of("code", -32602,
                    "message", "Malformed params for " + malformed.get("method"))), response.getBody());
        }
        Map<ResponseEntity<Map>, Integer> refused = Map.of(
                sendEarlier(Map.of("Accept", "*/*"), listTools()), 400,
                sendEarlier(Map.of("Content-Type", "text/plain"), listTools()), 415,
                sendEarlier(Map.of(), "{\"bookingId\":\"1\"}"), 400,
                sendEarlier(Map.of(), "[" + listTools() + "]"), 400,
                sendEarlier(Map.of(), "{"), 400);
        refused.forEach((response, status) -> {
            assertEquals(status, response.getStatusCode().value());
            assertEquals(Set.of("jsonrpc", "id", "error"), response.getBody().keySet());
            assertEquals(Set.of("code", "message"), ((Map<?, ?>) response.getBody().get("error")).keySet());
            assertFalse(json(response.getBody()).contains("bookingId"));
        });
    }

    private void payOnPage(Map<String, Object> awaiting) {
        String page = java.net.URI.create((String) ((Map<?, ?>) awaiting.get("checkout")).get("url")).getPath();
        String orderId = (String) ((Map<?, ?>) enterContact(page).getBody().get("payment")).get("orderId");
        onPage(HttpMethod.POST, page + "/confirm", Map.of("paymentKey", "pay_test_" + awaiting.get("bookingId"),
                "orderId", orderId, "amount", TOTAL));
    }

    private Map<String, Object> hold(String customerReference, int quantity, int total) {
        return Map.of("slotId", SLOT, "quantity", quantity, "customerReference", customerReference,
                "expectedTotalAmount", total);
    }

    private int bookingCount() {
        return count("select count(*) from bookings where tenant_id = ?", tenant);
    }

    private Map<String, Object> ok(Outcome outcome) {
        assertFalse(outcome.failed(), () -> String.valueOf(outcome.body()));
        return outcome.body();
    }

    private Map<String, Object> assertProblem(Outcome outcome, String code) {
        assertTrue(outcome.failed(), () -> String.valueOf(outcome.body()));
        assertEquals(code, outcome.body().get("code"));
        assertTrue(outcome.body().keySet().containsAll(
                Set.of("type", "title", "status", "code", "detail", "retryable", "correlationId")));
        return outcome.body();
    }

    private Outcome call(String key, String tool, Map<String, Object> arguments) {
        var result = client(key).tool(tool).arguments(arguments).call();
        return new Outcome(result.isError(),
                parsed(((io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().get(0)).text()));
    }

    private Outcome call(McpSyncClient client, String tool, Map<String, Object> arguments) {
        McpSchema.CallToolResult result = client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
        return new Outcome(result.isError(), parsed(((McpSchema.TextContent) result.content().get(0)).text()));
    }

    private io.modelcontextprotocol.modern.client.McpSyncClient client(String key) {
        return McpClient.sync(HttpClientMcpTransport.builder(rest.getRootUri() + "/mcp")
                .requestCustomizer(McpHttpRequestCustomizer.fromSync((request, headers, context) ->
                        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + key)))
                .build()).build();
    }

    private McpSyncClient earlierClient(String key) {
        return io.modelcontextprotocol.client.McpClient.sync(HttpClientStreamableHttpTransport.builder(rest.getRootUri())
                        .endpoint("/mcp")
                        .httpRequestCustomizer((builder, method, endpoint, body, context) ->
                                builder.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + key))
                        .build())
                .jsonSchemaValidator((schema, content) -> ValidationResponse.asValid(null))
                .build();
    }

    /** 규격을 어긴 요청까지 보낼 수 있게 직접 만든 요청. */
    private ResponseEntity<Map> send(String key, Map<String, String> changed, String body) {
        HttpHeaders headers = headers(key);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
        headers.set("MCP-Protocol-Version", CURRENT);
        headers.set("Mcp-Method", "tools/list");
        changed.forEach(headers::set);
        return rest.exchange("/mcp", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    /** 새 규격의 헤더가 없는 요청. */
    private ResponseEntity<Map> sendEarlier(Map<String, String> changed, String body) {
        HttpHeaders headers = headers(agent);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
        headers.setContentType(MediaType.APPLICATION_JSON);
        changed.forEach(headers::set);
        return rest.exchange("/mcp", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private String listTools() {
        return request("tools/list", Map.of());
    }

    private String request(String method, Map<String, Object> params) {
        return json(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", with(params, "_meta",
                Map.of("io.modelcontextprotocol/protocolVersion", CURRENT,
                        "io.modelcontextprotocol/clientCapabilities", Map.of()))));
    }

    private String json(Object value) {
        return json.writeValueAsString(value);
    }

    private Map<String, Object> parsed(String text) {
        return json.readValue(text, Map.class);
    }
}
