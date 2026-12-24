package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.apikey.ApiKeyService.IssuedApiKey;
import com.example.payment.infrastructure.util.ResourceReservationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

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
class ApiV1CatalogIntegrationTest extends ApiV1IntegrationTestSupport {

    @Autowired private InventoryHoldService holds;
    @Autowired private JwtEncoder tokens;
    @Autowired private ResourceReservationService resources;

    private String agent;

    @BeforeEach
    void issueAgentKey() {
        agent = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.SLOTS_READ));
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
        assertProblem(call(HttpMethod.DELETE, "/bookings/any/cancellation", server, null), 404, "RESOURCE_NOT_FOUND");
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

    // 예약 관리 화면

    @Test
    void merchantRegistersAndChangesTheCatalogOnTheScreen() {
        Map<String, Object> pottery = onScreen(HttpMethod.PUT, "/offerings/pottery",
                Map.of("title", "도자기 클래스", "description", "물레 체험")).getBody();
        assertEquals(Set.of("offeringId", "title", "description", "updatedAt"), pottery.keySet());
        ResponseEntity<Map> created = onScreen(HttpMethod.PUT, "/slots/slot-1", slot("pottery"));
        assertEquals(200, created.getStatusCode().value());
        assertEquals(Set.of("slotId", "offeringId", "title", "startsAt", "endsAt", "timeZone", "status", "unitPrice",
                "capacity", "availableQuantity", "maxQuantityPerBooking", "salesEndAt", "updatedAt"), created.getBody().keySet());
        assertStock("slot-1", 10, 10, 0);
        assertEquals("도자기 클래스", get("/slots/slot-1", agent).getBody().get("title"));

        hold("slot-1", 3);
        Map<String, Object> smaller = with(slot("pottery"), "capacity", 5);
        Map<String, Object> changed = onScreen(HttpMethod.PUT, "/slots/slot-1?updatedAt=" + created.getBody().get("updatedAt"),
                with(smaller, "status", "CLOSED")).getBody();
        assertEquals(List.of(5, 2, "CLOSED"),
                List.of(changed.get("capacity"), changed.get("availableQuantity"), changed.get("status")));
        assertStock("slot-1", 5, 2, 3);
        assertProblem(onScreen(HttpMethod.PUT, "/slots/slot-1?updatedAt=" + changed.get("updatedAt"),
                with(smaller, "capacity", 2)), 409, "SLOT_HAS_BOOKINGS");

        // 화면을 연 뒤에 바뀐 내용은 모르고 덮어쓰지 않는다. 이미 있는 것을 새로 등록하지도 않는다.
        for (Object stale : new Object[]{created.getBody().get("updatedAt"), null}) {
            assertProblem(onScreen(HttpMethod.PUT, "/slots/slot-1" + (stale != null ? "?updatedAt=" + stale : ""),
                    slot("pottery")), 409, "EDIT_CONFLICT");
        }
        assertEquals(200, putOffering(server, "pottery", "서버가 바꾼 이름").getStatusCode().value());
        assertProblem(onScreen(HttpMethod.PUT, "/offerings/pottery?updatedAt=" + pottery.get("updatedAt"),
                Map.of("title", "화면이 바꾼 이름")), 409, "EDIT_CONFLICT");
        assertProblem(onScreen(HttpMethod.PUT, "/offerings/unknown?updatedAt=" + pottery.get("updatedAt"),
                Map.of("title", "없는 상품")), 409, "EDIT_CONFLICT");
        assertStock("slot-1", 5, 2, 3);
        assertEquals(List.of("서버가 바꾼 이름"), ((List<Map<String, Object>>) rest.exchange("/api/admin/offerings",
                HttpMethod.GET, new HttpEntity<>(signedInHeaders(tenant, "ADMIN")), List.class).getBody())
                .stream().map(offering -> offering.get("title")).toList());
        assertEquals(List.of("BOOKING_OFFERING_SAVED", "BOOKING_SLOT_SAVED", "BOOKING_SLOT_SAVED"), jdbc.queryForList(
                "select action from security_audit_events where actor_id = ? and outcome = 'GRANTED' order by created_at",
                String.class, "USER-" + runId));
    }

    @Test
    void screenAlsoShowsSlotsThatCannotBeBooked() {
        putOffering(server, "pottery", "도자기 클래스");
        putOffering(server, "concert", "재즈 공연");
        OffsetDateTime now = OffsetDateTime.now(SEOUL).truncatedTo(ChronoUnit.HOURS);
        putSlot(server, "past", at(slot("pottery"), now.minusDays(3)));
        putSlot(server, "closed", with(at(slot("concert"), now.plusDays(1)), "status", "CLOSED"));
        putSlot(server, "full", with(at(slot("pottery"), now.plusDays(2)), "capacity", 1));
        hold("full", 1);

        String from = "from=" + now.minusDays(3).toInstant();
        assertEquals(List.of("past", "closed", "full"), slotIds(onScreen(HttpMethod.GET, "/slots?" + from, null)));
        assertEquals(List.of("past", "full"), slotIds(onScreen(HttpMethod.GET, "/slots?offeringId=pottery&" + from, null)));
        ResponseEntity<Map> upcoming = onScreen(HttpMethod.GET, "/slots?from=" + now.toInstant(), null);
        assertEquals(List.of("closed", "full"), slotIds(upcoming));
        // 마감이 지난 시간도 사업자가 정한 상태를 보여준다. 그대로 저장해도 판매 중지로 바뀌지 않아야 한다.
        assertEquals("OPEN", ((List<Map<String, Object>>) onScreen(HttpMethod.GET, "/slots?" + from, null)
                .getBody().get("items")).get(0).get("status"));
        assertInvalid(onScreen(HttpMethod.GET, "/slots", null), "from");

        // 한 쪽을 넘는 시간은 커서로 이어 읽는다.
        for (int i = 10; i < 60; i++) {
            putSlot(server, "many-" + i, at(slot("concert"), now.plusDays(4)));
        }
        ResponseEntity<Map> first = onScreen(HttpMethod.GET, "/slots?from=" + now.toInstant(), null);
        assertEquals(50, slotIds(first).size());
        ResponseEntity<Map> second = onScreen(HttpMethod.GET,
                "/slots?from=" + now.toInstant() + "&cursor=" + first.getBody().get("nextCursor"), null);
        assertEquals(List.of("many-58", "many-59"), slotIds(second));
        assertFalse(second.getBody().containsKey("nextCursor"));
    }

    @Test
    void catalogScreenIsOnlyForAdministratorsOfTheMerchant() {
        putOffering(server, "pottery", "도자기 클래스");
        putSlot(server, "slot-1", slot("pottery"));
        String slots = "/slots?from=" + Instant.now();

        for (String role : List.of("CUSTOMER", "SELLER")) {
            assertEquals(403, onScreen(tenant, role, HttpMethod.GET, slots, null).getStatusCode().value());
            assertEquals(403, onScreen(tenant, role, HttpMethod.PUT, "/slots/slot-2", slot("pottery")).getStatusCode().value());
            assertEquals(403, onScreen(tenant, role, HttpMethod.PUT, "/offerings/new", Map.of("title", "이름")).getStatusCode().value());
        }
        assertEquals(401, rest.exchange("/api/admin" + slots, HttpMethod.GET, json(server, null), String.class)
                .getStatusCode().value());
        assertEquals(List.of(), slotIds(onScreen(otherTenant, "ADMIN", HttpMethod.GET, slots, null)));
        // 다른 고객사의 상품에는 시간을 넣을 수 없다.
        assertProblem(onScreen(otherTenant, "ADMIN", HttpMethod.PUT, "/slots/slot-1", slot("pottery")),
                404, "OFFERING_NOT_FOUND");
        assertEquals(1, count("select count(*) from bookable_slots where slot_id = 'slot-1' and tenant_id in (?, ?)",
                tenant, otherTenant));
    }

    @Test
    void bookingManagersRunTheirOwnMerchantOnly() {
        putOffering(server, "pottery", "도자기 클래스");
        putSlot(server, "slot-1", slot("pottery"));
        String manager = token("BOOKING_MANAGER", tenant);
        Map<String, Object> newKey = Map.of("name", "예약 서버", "kind", "SERVER", "scopes", List.of("slots:read"));

        for (String path : List.of("/bookings", "/bookings/cancellations/summary", "/offerings",
                "/slots?from=" + Instant.now(), "/api-keys")) {
            assertEquals(200, signedIn(manager, tenant, HttpMethod.GET, "/api/admin" + path, null), path);
            assertEquals(403, signedIn(manager, otherTenant, HttpMethod.GET, "/api/admin" + path, null), path);
            // 고객사가 적히지 않은 토큰은 헤더로 고객사를 고를 수 없다.
            assertEquals(403, signedIn(token("BOOKING_MANAGER", null), tenant, HttpMethod.GET, "/api/admin" + path, null), path);
        }
        assertEquals(200, signedIn(manager, tenant, HttpMethod.PUT, "/api/admin/offerings/glass", Map.of("title", "유리 공예")));
        assertEquals(200, signedIn(manager, tenant, HttpMethod.PUT, "/api/admin/slots/slot-2", slot("glass")));
        assertEquals(201, signedIn(manager, tenant, HttpMethod.POST, "/api/admin/api-keys", newKey));
        assertEquals(403, signedIn(manager, otherTenant, HttpMethod.PUT, "/api/admin/offerings/glass", Map.of("title", "유리 공예")));
        assertEquals(403, signedIn(manager, otherTenant, HttpMethod.POST, "/api/admin/api-keys", newKey));
        assertEquals(0, count("select count(*) from bookable_offerings where tenant_id = ?", otherTenant));
    }

    @Test
    void bookingManagersCannotRunTheMarketplace() {
        String manager = token("BOOKING_MANAGER", tenant);

        for (String path : List.of("/api/admin/operations/queues", "/api/admin/operations/audit", "/api/sellers/moderation/listings",
                "/api/c2c/moderation/reports", "/api/system/inventory/reconcile", "/api/reservations/system/status",
                "/api/reservations/product/PROD-1/stats", "/actuator/metrics")) {
            assertEquals(403, signedIn(manager, tenant, HttpMethod.GET, path, null), path);
        }
        for (String path : List.of("/api/admin/payments/PAY-1/refund", "/api/admin/operations/queues/refunds/items/1/actions/retry",
                "/api/sellers/moderation/SELLER-1/approve", "/api/sellers/SELLER-1/payouts/PAYOUT-1/release",
                "/api/system/inventory/reconcile", "/api/queue/clear", "/api/marketplace/events/EVENT-1/raffle/draw",
                "/api/marketplace/events/EVENT-1/auction/close")) {
            assertEquals(403, signedIn(manager, tenant, HttpMethod.POST, path, null), path);
        }
        // 관리자의 토큰에는 같은 주소가 열려 있다.
        assertEquals(200, signedIn(token("ADMIN", tenant), tenant, HttpMethod.GET, "/api/admin/operations/queues", null));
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
        List<Integer> offeringStatuses = sorted(together(6,
                i -> putOffering(server, "pottery", "도자기 클래스").getStatusCode().value()));
        List<Integer> slotStatuses = sorted(together(6,
                i -> putSlot(server, "slot-1", slot("pottery")).getStatusCode().value()));

        assertEquals(List.of(200, 200, 200, 200, 200, 201), offeringStatuses);
        assertEquals(List.of(200, 200, 200, 200, 200, 201), slotStatuses);
        assertEquals(1, count("select count(*) from products where id in (select product_id from bookable_slots where tenant_id = ?)", tenant));
        assertStock("slot-1", 10, 10, 0);
    }

    /** 고객사의 관리자가 예약 관리 화면에서 보낸 요청 */
    private ResponseEntity<Map> onScreen(HttpMethod method, String path, Object body) {
        return onScreen(tenant, "ADMIN", method, path, body);
    }

    private ResponseEntity<Map> onScreen(String tenantId, String role, HttpMethod method, String path, Object body) {
        HttpHeaders headers = signedInHeaders(tenantId, role);
        headers.set("X-EverySale-Customer-Id", "USER-" + runId);
        return rest.exchange("/api/admin" + path, method, new HttpEntity<>(body, headers), Map.class);
    }

    /** 로그인 서비스가 발급한 것과 같은 모양의 토큰. 목 인증은 헤더를 그대로 믿으므로 고객사 확인을 시험할 수 없다. */
    private String token(String role, String tenantId) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().subject("USER-" + runId)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).claim("roles", List.of(role));
        if (tenantId != null) {
            claims.claim("tenant_id", tenantId);
        }
        return tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
    }

    private int signedIn(String token, String tenantId, HttpMethod method, String path, Object body) {
        HttpHeaders headers = headers(token);
        headers.set("X-Tenant-Id", tenantId);
        return rest.exchange(path, method, new HttpEntity<>(body, headers), String.class).getStatusCode().value();
    }

    private List<Integer> sorted(List<Integer> values) {
        return values.stream().sorted().toList();
    }

    private String hold(String slotId, int quantity) {
        String reservationId = "V1-" + UUID.randomUUID();
        holds.hold(reservationId, productId(slotId), "CUST-" + runId, quantity, LocalDateTime.now().plusMinutes(10),
                "CHECKOUT", null, null);
        return reservationId;
    }

    private List<String> slotIds(ResponseEntity<Map> page) {
        assertEquals(200, page.getStatusCode().value(), () -> String.valueOf(page.getBody()));
        return ((List<Map<String, Object>>) page.getBody().get("items")).stream()
                .map(item -> (String) item.get("slotId")).toList();
    }
}
