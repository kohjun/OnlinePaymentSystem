package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.apikey.ApiKeyService;
import com.example.payment.infrastructure.security.apikey.ApiKeyService.IssuedApiKey;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.LocalDateTime;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v1 1단계: 권한이 없는 키와 다른 고객사의 키는 거절되고, 등록한 시간의 재고는 엔진과 맞아야 한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiV1CatalogIntegrationTest extends TestcontainersIntegrationSupport {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Autowired private TestRestTemplate rest;
    @Autowired private ApiKeyService apiKeys;
    @Autowired private InventoryHoldService holds;
    @Autowired private ResourceReservationService resources;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JdbcTemplate jdbc;

    private final String runId = UUID.randomUUID().toString().substring(0, 8);
    private final String tenant = "tenant-a-" + runId;
    private final String otherTenant = "tenant-b-" + runId;
    private String server;
    private String agent;
    private String otherServer;

    @BeforeEach
    void issueKeys() {
        server = key(tenant, ApiKeyKind.SERVER, EnumSet.allOf(ApiScope.class));
        agent = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.SLOTS_READ));
        otherServer = key(otherTenant, ApiKeyKind.SERVER, EnumSet.allOf(ApiScope.class));
    }

    // 키가 없거나 쓸 수 없음

    @ParameterizedTest
    @CsvSource({"GET, /slots", "GET, /slots/any", "PUT, /slots/any", "PUT, /offerings/any", "GET, /anything-else"})
    void requestsWithoutAUsableKeyAreRejected(String method, String path) {
        String unknown = "esk_server_" + "A".repeat(43);
        for (String presented : new String[]{null, "nonsense", unknown}) {
            var response = call(HttpMethod.valueOf(method), path, presented, method.equals("PUT") ? "{}" : null);

            assertProblem(response, 401, "AUTHENTICATION_REQUIRED");
            assertEquals("Bearer", response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE));
        }
    }

    @Test
    void revokedAndExpiredKeysStopWorkingImmediately() {
        IssuedApiKey revocable = apiKeys.issue(tenant, "폐기할 키", ApiKeyKind.SERVER, Set.of(ApiScope.SLOTS_READ), null, "admin");
        assertEquals(200, get("/slots", revocable.secret()).getStatusCode().value());
        apiKeys.revoke(tenant, revocable.apiKey().getApiKeyId(), "admin");
        assertProblem(get("/slots", revocable.secret()), 401, "AUTHENTICATION_REQUIRED");

        IssuedApiKey expiring = apiKeys.issue(tenant, "만료될 키", ApiKeyKind.SERVER, Set.of(ApiScope.SLOTS_READ),
                Instant.now().plus(1, ChronoUnit.HOURS), "admin");
        assertEquals(200, get("/slots", expiring.secret()).getStatusCode().value());
        jdbc.update("update api_keys set expires_at = now() where api_key_id = ?", expiring.apiKey().getApiKeyId());
        assertProblem(get("/slots", expiring.secret()), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void marketplaceTokensAndApiKeysDoNotCrossOver() {
        var signup = rest.exchange("/api/auth/signup", HttpMethod.POST, json(null, Map.of(
                "email", "v1-" + runId + "@example.com", "password", "Passw0rd!" + runId, "displayName", "v1")), Map.class);
        assertEquals(201, signup.getStatusCode().value());
        String marketplaceToken = (String) signup.getBody().get("accessToken");

        assertEquals(200, rest.exchange("/api/me", HttpMethod.GET, json(marketplaceToken, null), Map.class)
                .getStatusCode().value());
        assertProblem(get("/slots", marketplaceToken), 401, "AUTHENTICATION_REQUIRED");
        assertEquals(401, rest.exchange("/api/me", HttpMethod.GET, json(server, null), String.class)
                .getStatusCode().value());
        assertEquals(401, rest.exchange("/api/admin/api-keys", HttpMethod.GET, json(server, null), String.class)
                .getStatusCode().value());
    }

    // 권한이 없음

    @Test
    void keysWithoutTheScopeAreRejectedAndToldWhichOneIsMissing() {
        putOffering(server, "pottery", "도자기 클래스");

        for (var response : List.of(
                putOffering(agent, "pottery", "바뀐 이름"),
                putSlot(agent, "slot-1", slot("pottery")))) {
            assertProblem(response, 403, "ACCESS_DENIED");
            assertEquals("catalog:write", response.getBody().get("requiredScope"));
        }
        assertEquals("도자기 클래스", jdbc.queryForObject(
                "select title from bookable_offerings where tenant_id = ? and offering_id = 'pottery'", String.class, tenant));
        assertEquals(0, count("select count(*) from bookable_slots where tenant_id = ?", tenant));

        String writeOnly = key(tenant, ApiKeyKind.SERVER, Set.of(ApiScope.CATALOG_WRITE));
        for (String path : List.of("/slots", "/slots/slot-1", "/slots/slot-1/units")) {
            var response = get(path, writeOnly);
            assertProblem(response, 403, "ACCESS_DENIED");
            assertEquals("slots:read", response.getBody().get("requiredScope"));
        }
    }

    @Test
    void routesOutsideTheContractAreNotOpenToAnyKey() {
        assertProblem(get("/offerings/pottery", server), 404, "RESOURCE_NOT_FOUND");
        assertProblem(call(HttpMethod.DELETE, "/slots/slot-1", server, null), 404, "RESOURCE_NOT_FOUND");
        assertProblem(call(HttpMethod.POST, "/bookings", server, "{}"), 404, "RESOURCE_NOT_FOUND");
    }

    // 다른 고객사

    @Test
    void anotherTenantsKeyCannotSeeOrChangeAnything() {
        putOffering(server, "pottery", "도자기 클래스");
        putSlot(server, "slot-1", slot("pottery"));

        assertProblem(get("/slots/slot-1", otherServer), 404, "SLOT_NOT_FOUND");
        assertProblem(get("/slots/slot-1/units", otherServer), 404, "SLOT_NOT_FOUND");
        assertEquals(List.of(), slotIds(get("/slots", otherServer)));
        // 다른 고객사의 예약 상품에 시간을 붙일 수 없다.
        assertProblem(putSlot(otherServer, "slot-2", slot("pottery")), 404, "OFFERING_NOT_FOUND");

        // 같은 식별자를 써도 서로 다른 행이다.
        assertEquals(201, putOffering(otherServer, "pottery", "다른 회사 클래스").getStatusCode().value());
        assertEquals(201, putSlot(otherServer, "slot-1", with(slot("pottery"), "capacity", 3)).getStatusCode().value());
        assertEquals("도자기 클래스", get("/slots/slot-1", server).getBody().get("title"));
        assertEquals(10, get("/slots/slot-1", server).getBody().get("availableQuantity"));
        assertEquals(3, get("/slots/slot-1", otherServer).getBody().get("availableQuantity"));
    }

    @Test
    void tenantHeadersCannotOverrideTheKey() {
        putOffering(server, "pottery", "도자기 클래스");
        putSlot(server, "slot-1", slot("pottery"));

        HttpHeaders headers = headers(otherServer);
        headers.set("X-Tenant-Id", tenant);
        headers.set("X-Partner-Id", tenant);
        var response = rest.exchange("/api/v1/slots/slot-1", HttpMethod.GET, new HttpEntity<>(headers), Map.class);

        assertProblem(response, 404, "SLOT_NOT_FOUND");
        assertNull(response.getHeaders().getFirst("X-Tenant-Id"));
        assertNotNull(response.getHeaders().getFirst("X-Correlation-Id"));
    }

    // 키 발급

    @Test
    void administratorsManageKeysOfTheirTenantOnly() {
        Map<String, Object> request = Map.of("name", "예약 서버", "kind", "SERVER",
                "scopes", List.of("slots:read", "catalog:write"));

        var issued = admin(HttpMethod.POST, "", tenant, "ADMIN", request);
        assertEquals(201, issued.getStatusCode().value());
        Map<?, ?> body = (Map<?, ?>) issued.getBody();
        String secret = (String) body.get("key");
        assertEquals(tenant, body.get("tenantId"));
        assertEquals(List.of("slots:read", "catalog:write"), body.get("scopes"));
        assertTrue(secret.endsWith((String) body.get("hint")));
        assertEquals(200, get("/slots", secret).getStatusCode().value());
        // 원문은 응답에만 있고 DB와 목록에는 없다.
        assertEquals(0, count("select count(*) from api_keys where key_hash = ? or name like ?", secret, "%" + secret + "%"));
        String listed = String.valueOf(admin(HttpMethod.GET, "", tenant, "ADMIN", null).getBody());
        assertTrue(listed.contains((String) body.get("apiKeyId")));
        assertFalse(listed.contains(secret));

        String revoke = "/" + body.get("apiKeyId") + "/revoke";
        assertEquals(404, admin(HttpMethod.POST, revoke, otherTenant, "ADMIN", null).getStatusCode().value());
        assertEquals(403, admin(HttpMethod.POST, revoke, tenant, "CUSTOMER", null).getStatusCode().value());
        assertEquals(403, admin(HttpMethod.POST, "", tenant, "CUSTOMER", request).getStatusCode().value());
        assertEquals(200, get("/slots", secret).getStatusCode().value());
        assertEquals(200, admin(HttpMethod.POST, revoke, tenant, "ADMIN", null).getStatusCode().value());
        assertProblem(get("/slots", secret), 401, "AUTHENTICATION_REQUIRED");
    }

    @ParameterizedTest
    @CsvSource({"catalog:write", "cancellations:approve"})
    void agentKeysCannotBeIssuedWithMerchantScopes(String scope) {
        var refused = admin(HttpMethod.POST, "", tenant, "ADMIN",
                Map.of("name", "에이전트", "kind", "AGENT", "scopes", List.of("slots:read", scope)));

        assertEquals(400, refused.getStatusCode().value());
        assertTrue(String.valueOf(refused.getBody()).contains(scope));
        // 발급 코드를 거치지 않아도 DB가 막는다.
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "update api_keys set scopes = ? where tenant_id = ? and kind = 'AGENT'", "slots:read " + scope, tenant));
    }

    // 등록과 조회

    @Test
    void registeredSlotIsReturnedInTheContractShapeAndPutIsRepeatable() {
        var created = call(HttpMethod.PUT, "/offerings/pottery", server, Map.of("title", "도자기 클래스", "description", "2시간"));
        assertEquals(201, created.getStatusCode().value());
        assertEquals(Map.of("offeringId", "pottery", "title", "도자기 클래스", "description", "2시간"), created.getBody());
        assertEquals(200, putOffering(server, "pottery", "도자기 원데이 클래스").getStatusCode().value());

        Map<String, Object> input = new HashMap<>(Map.of(
                "offeringId", "pottery", "startsAt", "2027-01-09T05:00:00Z", "endsAt", "2027-01-09T16:00:00+09:00",
                "timeZone", "Asia/Seoul", "seating", "GENERAL", "capacity", 6,
                "unitPrice", Map.of("amount", 35000, "currency", "KRW"),
                "refundableUntil", "2027-01-08T14:00:00+09:00"));
        var first = putSlot(server, "pottery-1", input);
        assertEquals(201, first.getStatusCode().value());
        assertEquals(Map.ofEntries(
                Map.entry("slotId", "pottery-1"), Map.entry("offeringId", "pottery"),
                Map.entry("title", "도자기 원데이 클래스"),
                Map.entry("startsAt", "2027-01-09T14:00:00+09:00"), Map.entry("endsAt", "2027-01-09T16:00:00+09:00"),
                Map.entry("timeZone", "Asia/Seoul"), Map.entry("status", "OPEN"), Map.entry("seating", "GENERAL"),
                Map.entry("unitPrice", Map.of("amount", 35000, "currency", "KRW")),
                Map.entry("availableQuantity", 6), Map.entry("maxQuantityPerBooking", 4),
                Map.entry("salesEndAt", "2027-01-09T14:00:00+09:00"),
                Map.entry("refundableUntil", "2027-01-08T14:00:00+09:00")), first.getBody());

        var repeated = putSlot(server, "pottery-1", input);
        assertEquals(200, repeated.getStatusCode().value());
        assertEquals(first.getBody(), repeated.getBody());
        assertEquals(first.getBody(), get("/slots/pottery-1", agent).getBody());
        assertEquals(Map.of("items", List.of()), get("/slots/pottery-1/units", agent).getBody());

        input.remove("refundableUntil");
        assertFalse(putSlot(server, "pottery-1", input).getBody().containsKey("refundableUntil"));
    }

    @Test
    void invalidInputIsRejectedWithEveryReasonAndSavesNothing() {
        putOffering(server, "pottery", "도자기 클래스");
        Map<String, Object> invalid = slot("pottery");
        invalid.put("startsAt", "2027-01-09 14:00");
        invalid.put("timeZone", "KST+9");
        invalid.put("capacity", 0);
        invalid.put("unitPrice", Map.of("amount", 100_000_000, "currency", "USD"));

        var response = putSlot(server, "slot-1", invalid);
        assertProblem(response, 400, "VALIDATION_FAILED");
        assertEquals(Set.of("startsAt", "timeZone", "capacity", "unitPrice.amount", "unitPrice.currency"),
                ((Map<?, ?>) response.getBody().get("errors")).keySet());

        assertInvalid(putSlot(server, "slot-1", with(slot("pottery"), "capcity", 5)), "capcity");
        assertInvalid(putSlot(server, "slot-1", with(slot("pottery"), "capacity", "5")), "capacity");
        assertInvalid(putSlot(server, "slot-1", with(slot("pottery"), "endsAt", slot("pottery").get("startsAt"))), "endsAt");
        assertInvalid(putSlot(server, "slot-1", with(slot("pottery"), "units", List.of())), "units");
        assertInvalid(putSlot(server, "bad id", slot("pottery")), "slotId");
        // 지정 좌석은 뒤 단계에서 지원한다.
        Map<String, Object> assigned = with(slot("pottery"), "seating", "ASSIGNED");
        assigned.remove("capacity");
        assigned.put("units", List.of(Map.of("unitId", "A-1", "label", "A열 1번")));
        assertInvalid(putSlot(server, "slot-1", assigned), "seating");

        assertProblem(call(HttpMethod.PUT, "/slots/slot-1", server, "{\"offeringId\": "), 400, "MALFORMED_REQUEST_BODY");
        assertProblem(call(HttpMethod.PUT, "/slots/slot-1", server, null), 400, "MALFORMED_REQUEST_BODY");
        assertEquals(0, count("select count(*) from bookable_slots where tenant_id = ?", tenant));
    }

    @Test
    void searchReturnsBookableSlotsInOrderAcrossPages() {
        putOffering(server, "pottery", "Pottery 100% 체험");
        putOffering(server, "concert", "재즈 공연");
        OffsetDateTime day = OffsetDateTime.now(SEOUL).plusDays(3).truncatedTo(ChronoUnit.HOURS);
        putSlot(server, "c", at(slot("pottery"), day.plusHours(2)));
        putSlot(server, "b", at(slot("pottery"), day));
        putSlot(server, "a", at(slot("concert"), day));
        putSlot(server, "small", with(at(slot("concert"), day.plusHours(3)), "capacity", 1));
        putSlot(server, "closed", with(at(slot("pottery"), day), "status", "CLOSED"));
        putSlot(server, "ended", with(at(slot("pottery"), day), "salesEndAt", format(OffsetDateTime.now().minusMinutes(1))));
        putSlot(server, "sold-out", with(at(slot("pottery"), day), "capacity", 1));
        hold("sold-out", 1);
        putSlot(server, "far", at(slot("pottery"), day.plusDays(40)));

        assertEquals(List.of("a", "b", "c", "small"), slotIds(get("/slots", agent)));

        var firstPage = get("/slots?limit=3", agent);
        assertEquals(List.of("a", "b", "c"), slotIds(firstPage));
        var secondPage = get("/slots?limit=3&cursor=" + firstPage.getBody().get("nextCursor"), agent);
        assertEquals(List.of("small"), slotIds(secondPage));
        assertFalse(secondPage.getBody().containsKey("nextCursor"));

        assertEquals(List.of("b", "c"), slotIds(get("/slots?offeringId=pottery", agent)));
        assertEquals(List.of("b", "c"), slotIds(get("/slots?q=POTTERY", agent)));
        assertEquals(List.of("b", "c"), slotIds(get("/slots?q=100%25", agent)));
        assertEquals(List.of(), slotIds(get("/slots?q=1%25체험", agent)));
        assertEquals(List.of("a", "b", "c"), slotIds(get("/slots?minAvailable=2", agent)));
        // 양 끝 시각을 포함한다.
        assertEquals(List.of("a", "b", "c"), slotIds(get("/slots?from=" + utc(day) + "&to=" + utc(day.plusHours(2)), agent)));
        assertEquals(List.of("far"), slotIds(get("/slots?from=" + utc(day.plusDays(1)) + "&to=" + utc(day.plusDays(60)), agent)));
        // 목록에 없어도 하나씩은 조회할 수 있다.
        assertEquals("CLOSED", get("/slots/ended", agent).getBody().get("status"));
        assertEquals(0, get("/slots/sold-out", agent).getBody().get("availableQuantity"));
    }

    @ParameterizedTest
    @CsvSource({"limit=51, limit", "limit=many, limit", "minAvailable=0, minAvailable", "cursor=broken, cursor",
            "from=2027-01-09, from", "from=2027-01-09T00:00:00Z&to=2027-04-10T00:00:00Z, to",
            "from=2027-01-09T00:00:00Z&to=2027-01-08T00:00:00Z, to", "offeringId=a.b, offeringId", "q=%20, q"})
    void invalidSearchConditionsAreExplained(String query, String field) {
        assertInvalid(get("/slots?" + query, agent), field);
    }

    // 재고

    @Test
    void slotsWithBookingsKeepWhatWasSold() {
        putOffering(server, "pottery", "도자기 클래스");
        putOffering(server, "concert", "재즈 공연");
        Map<String, Object> original = slot("pottery");
        putSlot(server, "slot-1", original);
        String held = hold("slot-1", 3);
        String confirmed = hold("slot-1", 2);
        holds.confirm(confirmed, "ORDER-" + runId, "PAY-" + runId);

        for (Map<String, Object> change : List.of(
                with(original, "capacity", 4),
                with(original, "offeringId", "concert"),
                at(original, OffsetDateTime.now(SEOUL).plusDays(9).truncatedTo(ChronoUnit.HOURS)))) {
            assertProblem(putSlot(server, "slot-1", change), 409, "SLOT_HAS_BOOKINGS");
        }
        assertStock("slot-1", 10, 5, 3);

        // 잡힌 수량까지 줄이거나 늘리는 것, 가격과 판매 상태는 바꿀 수 있다.
        assertEquals(200, putSlot(server, "slot-1", with(original, "capacity", 5)).getStatusCode().value());
        assertStock("slot-1", 5, 0, 3);
        Map<String, Object> larger = with(original, "capacity", 8);
        larger.put("unitPrice", Map.of("amount", 40000, "currency", "KRW"));
        larger.put("status", "CLOSED");
        var changed = putSlot(server, "slot-1", larger);
        assertEquals(200, changed.getStatusCode().value());
        assertEquals(3, changed.getBody().get("availableQuantity"));
        assertEquals("CLOSED", changed.getBody().get("status"));
        assertStock("slot-1", 8, 3, 3);

        holds.release(held, "CANCELLED");
        assertStock("slot-1", 8, 6, 0);
    }

    @Test
    void capacityFollowsStockThatOnlyRedisKnowsAbout() {
        putOffering(server, "pottery", "도자기 클래스");
        putSlot(server, "slot-1", slot("pottery"));
        String stock = "inventory:" + productId("slot-1");

        // 선점은 Redis에서 먼저 잡고 DB에 적는다. 그 사이에 정원을 줄이면 안 된다.
        resources.reserveResource(stock, 4, java.time.Duration.ofMinutes(5), "IN-FLIGHT-" + runId);
        assertProblem(putSlot(server, "slot-1", with(slot("pottery"), "capacity", 3)), 409, "SLOT_HAS_BOOKINGS");
        assertEquals(10, count("select total_quantity from inventory where product_id = ?", productId("slot-1")));
        resources.releaseResource(stock, 4, "IN-FLIGHT-" + runId);

        // Redis를 잃어도 같은 내용을 다시 등록하면 DB의 수량으로 되살아난다.
        hold("slot-1", 2);
        redis.delete(stock);
        assertEquals(200, putSlot(server, "slot-1", slot("pottery")).getStatusCode().value());
        assertStock("slot-1", 10, 8, 2);
    }

    @Test
    void concurrentFirstRegistrationsCreateOneSlot() throws Exception {
        List<Integer> offeringStatuses = together(6, () -> putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        List<Integer> slotStatuses = together(6, () -> putSlot(server, "slot-1", slot("pottery")).getStatusCode().value());

        assertEquals(List.of(200, 200, 200, 200, 200, 201), offeringStatuses);
        assertEquals(List.of(200, 200, 200, 200, 200, 201), slotStatuses);
        assertEquals(1, count("select count(*) from products where id in (select product_id from bookable_slots where tenant_id = ?)", tenant));
        assertStock("slot-1", 10, 10, 0);
    }

    private List<Integer> together(int threads, Callable<Integer> request) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> pending = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                pending.add(executor.submit(() -> {
                    start.await();
                    return request.call();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : pending) {
                statuses.add(result.get());
            }
            return statuses.stream().sorted().toList();
        } finally {
            executor.shutdownNow();
        }
    }

    private String key(String tenantId, ApiKeyKind kind, Set<ApiScope> scopes) {
        return apiKeys.issue(tenantId, "테스트 키", kind, scopes, null, "integration-test").secret();
    }

    private String hold(String slotId, int quantity) {
        String reservationId = "V1-" + UUID.randomUUID();
        holds.hold(reservationId, productId(slotId), "CUST-" + runId, quantity, LocalDateTime.now().plusMinutes(10),
                "CHECKOUT", null, null);
        return reservationId;
    }

    private String productId(String slotId) {
        return jdbc.queryForObject("select product_id from bookable_slots where tenant_id = ? and slot_id = ?",
                String.class, tenant, slotId);
    }

    private void assertStock(String slotId, int total, int available, int reserved) {
        String productId = productId(slotId);
        Map<String, Object> database = jdbc.queryForMap(
                "select total_quantity, available_quantity, reserved_quantity from inventory where product_id = ?", productId);
        assertEquals(Map.of("total_quantity", total, "available_quantity", available, "reserved_quantity", reserved), database);
        assertEquals(Map.of("total", String.valueOf(total), "available", String.valueOf(available),
                "reserved", String.valueOf(reserved)), redis.opsForHash().entries("inventory:" + productId));
    }

    private void assertProblem(ResponseEntity<Map> response, int status, String code) {
        assertEquals(status, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
        assertEquals(code, response.getBody().get("code"));
        assertTrue(MediaType.APPLICATION_PROBLEM_JSON.isCompatibleWith(response.getHeaders().getContentType()));
        assertTrue(response.getBody().keySet().containsAll(
                Set.of("type", "title", "status", "code", "detail", "retryable", "correlationId")));
        assertEquals(response.getHeaders().getFirst("X-Correlation-Id"), response.getBody().get("correlationId"));
    }

    private void assertInvalid(ResponseEntity<Map> response, String field) {
        assertProblem(response, 400, "VALIDATION_FAILED");
        assertEquals(Set.of(field), ((Map<?, ?>) response.getBody().get("errors")).keySet());
    }

    private int count(String sql, Object... arguments) {
        return jdbc.queryForObject(sql, Integer.class, arguments);
    }

    private List<String> slotIds(ResponseEntity<Map> page) {
        assertEquals(200, page.getStatusCode().value(), () -> String.valueOf(page.getBody()));
        return ((List<Map<String, Object>>) page.getBody().get("items")).stream()
                .map(item -> (String) item.get("slotId")).toList();
    }

    private Map<String, Object> slot(String offeringId) {
        return at(new HashMap<>(Map.of("offeringId", offeringId, "timeZone", "Asia/Seoul", "seating", "GENERAL",
                        "capacity", 10, "unitPrice", Map.of("amount", 35000, "currency", "KRW"))),
                OffsetDateTime.now(SEOUL).plusDays(5).truncatedTo(ChronoUnit.DAYS));
    }

    private Map<String, Object> at(Map<String, Object> slot, OffsetDateTime start) {
        Map<String, Object> moved = with(slot, "startsAt", format(start));
        moved.put("endsAt", format(start.plusHours(2)));
        return moved;
    }

    private Map<String, Object> with(Map<String, Object> slot, String field, Object value) {
        Map<String, Object> changed = new HashMap<>(slot);
        changed.put(field, value);
        return changed;
    }

    private String format(OffsetDateTime time) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.truncatedTo(ChronoUnit.SECONDS));
    }

    private String utc(OffsetDateTime time) {
        return time.toInstant().toString();
    }

    private ResponseEntity<Map> putOffering(String key, String offeringId, String title) {
        return call(HttpMethod.PUT, "/offerings/" + offeringId, key, Map.of("title", title));
    }

    private ResponseEntity<Map> putSlot(String key, String slotId, Map<String, Object> slot) {
        return call(HttpMethod.PUT, "/slots/" + slotId, key, slot);
    }

    private ResponseEntity<Map> get(String path, String key) {
        return call(HttpMethod.GET, path, key, null);
    }

    private ResponseEntity<Map> call(HttpMethod method, String path, String key, Object body) {
        return rest.exchange(java.net.URI.create(rest.getRootUri() + "/api/v1" + path.replace(" ", "%20")),
                method, json(key, body), Map.class);
    }

    private ResponseEntity<Object> admin(HttpMethod method, String path, String tenantId, String role, Object body) {
        HttpHeaders headers = headers(null);
        headers.set("X-Tenant-Id", tenantId);
        headers.set("X-EverySale-Roles", role);
        return rest.exchange("/api/admin/api-keys" + path, method, new HttpEntity<>(body, headers), Object.class);
    }

    private HttpEntity<Object> json(String key, Object body) {
        return new HttpEntity<>(body, headers(key));
    }

    private HttpHeaders headers(String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.setBearerAuth(key);
        }
        return headers;
    }
}
