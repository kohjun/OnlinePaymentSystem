package com.example.payment;

import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 운영 설정처럼 고객사 하나로 고정한 배포에서, 관리자가 등록한 다른 사업자가 예약만 따로 받는다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.tenancy.mode=SINGLE_TENANT",
        "app.tenancy.allowed-tenant-id=" + MultiMerchantIntegrationTest.OPERATOR,
        "app.tenancy.bind-token-claims=true",
        "app.tenancy.require-token-tenant-claim=true"
})
@SuppressWarnings("unchecked")
class MultiMerchantIntegrationTest extends ApiV1IntegrationTestSupport {

    static final String OPERATOR = "operator-tenant";

    private String operator;
    private String manager;

    @BeforeEach
    void signIn() {
        operator = token("ADMIN", OPERATOR);
        manager = token("BOOKING_MANAGER", tenant);
    }

    @Test
    void merchantKeysWorkOnlyWhileTheMerchantIsRegisteredAndActive() {
        assertProblem(get("/slots", server), 401, "AUTHENTICATION_REQUIRED");

        ResponseEntity<Object> registered = register(tenant, "흙공방");
        assertEquals(201, registered.getStatusCode().value(), () -> String.valueOf(registered.getBody()));
        assertEquals("ACTIVE", ((Map<String, Object>) registered.getBody()).get("status"));
        assertEquals(200, get("/slots", server).getStatusCode().value());
        // 등록하지 않은 고객사의 키는 그대로 막혀 있다.
        assertProblem(get("/slots", otherServer), 401, "AUTHENTICATION_REQUIRED");

        assertEquals(200, status(operator, HttpMethod.POST, "/api/admin/merchants/" + tenant + "/suspend", null));
        assertProblem(get("/slots", server), 401, "AUTHENTICATION_REQUIRED");
        assertEquals(403, status(manager, HttpMethod.GET, "/api/me", null));
        assertEquals(403, status(manager, HttpMethod.GET, "/api/admin/bookings", null));

        assertEquals(200, status(operator, HttpMethod.POST, "/api/admin/merchants/" + tenant + "/resume", null));
        assertEquals(200, get("/slots", server).getStatusCode().value());
        assertEquals(200, status(manager, HttpMethod.GET, "/api/admin/bookings", null));
        assertEquals(200, get("/slots", key(OPERATOR, ApiKeyKind.SERVER, Set.of(ApiScope.SLOTS_READ))).getStatusCode().value());
    }

    @Test
    void managersRunTheirOwnMerchantWithTheirLogin() {
        assertEquals(403, status(manager, HttpMethod.GET, "/api/me", null));
        register(tenant, "흙공방");
        register(otherTenant, "유리공방");

        Map<String, Object> me = body(manager, HttpMethod.GET, "/api/me", null);
        assertEquals("흙공방", ((Map<String, Object>) me.get("merchant")).get("name"));
        assertEquals(List.of("BOOKING_MANAGER"), me.get("roles"));
        // 마켓 회원이 아니므로 회원 정보를 만들지 않는다.
        assertEquals(0, count("select count(*) from users where user_id = ?", "USER-" + runId));

        String offering = "pottery-" + runId;
        String slot = "slot-" + runId;
        assertEquals(200, status(manager, HttpMethod.PUT, "/api/admin/offerings/" + offering, Map.of("title", "도자기 클래스")));
        assertEquals(200, status(manager, HttpMethod.PUT, "/api/admin/slots/" + slot, free(slot(offering))));
        String key = (String) body(manager, HttpMethod.POST, "/api/admin/api-keys", Map.of(
                "name", "예약 서버", "kind", "SERVER", "scopes", List.of("slots:read"))).get("key");
        assertEquals(1, ((List<?>) get("/slots", key).getBody().get("items")).size());

        for (String path : List.of("/api/admin/offerings", "/api/admin/slots?from=" + Instant.now())) {
            assertTrue(String.valueOf(send(manager, HttpMethod.GET, path, null).getBody()).contains(offering), path);
            for (String other : List.of(token("BOOKING_MANAGER", otherTenant), operator)) {
                ResponseEntity<Object> shown = send(other, HttpMethod.GET, path, null);
                assertEquals(200, shown.getStatusCode().value(), path);
                assertFalse(String.valueOf(shown.getBody()).contains(offering), path);
            }
        }
        assertEquals(List.of(tenant), jdbc.queryForList(
                "select tenant_id from bookable_slots where slot_id = ?", String.class, slot));
    }

    @Test
    void merchantLoginsNeverReachTheMarketplace() {
        register(tenant, "흙공방");

        for (String roles : List.of("BOOKING_MANAGER", "BOOKING_MANAGER,ADMIN,CUSTOMER,SELLER")) {
            String login = token(roles, tenant);
            for (String path : List.of("/api/marketplace/events", "/api/marketplace/events/page", "/api/me/seller-profile",
                    "/api/orders/ORD-1", "/api/admin/merchants", "/api/admin/operations/queues", "/actuator/metrics",
                    "/%61pi/admin/merchants", "/%61pi/admin/operations/queues", "/%61pi/marketplace/events")) {
                assertEquals(403, status(login, HttpMethod.GET, path, null), roles + " " + path);
            }
            assertEquals(403, status(login, HttpMethod.POST, "/api/me/seller-profile", Map.of("sellerName", "흙공방")));
            assertEquals(403, status(login, HttpMethod.POST, "/api/admin/merchants",
                    Map.of("tenantId", otherTenant, "name", "유리공방")));
        }
        // 예약 담당 역할이 없으면 등록한 사업자의 계정이라도 들어오지 못한다.
        assertEquals(403, status(token("ADMIN", tenant), HttpMethod.GET, "/api/admin/bookings", null));
        assertEquals(403, status(token("BOOKING_MANAGER", null), HttpMethod.GET, "/api/admin/bookings", null));
        assertEquals(0, count("select count(*) from merchants where tenant_id = ?", otherTenant));
    }

    @Test
    void onlyTheOperatorsAdminsManageMerchants() {
        for (String role : List.of("BOOKING_MANAGER", "CUSTOMER", "SELLER")) {
            String login = token(role, OPERATOR);
            assertEquals(403, status(login, HttpMethod.GET, "/api/admin/merchants", null), role);
            assertEquals(403, status(login, HttpMethod.POST, "/api/admin/merchants",
                    Map.of("tenantId", tenant, "name", "흙공방")), role);
        }
        for (Map<String, String> wrong : List.of(Map.of("tenantId", "흙공방", "name", "흙공방"),
                Map.of("tenantId", "a".repeat(65), "name", "흙공방"), Map.of("tenantId", tenant, "name", " "))) {
            assertEquals(400, status(operator, HttpMethod.POST, "/api/admin/merchants", wrong), wrong.toString());
        }
        assertEquals(409, register(OPERATOR, "운영하는 곳").getStatusCode().value());
        assertEquals(404, status(operator, HttpMethod.POST, "/api/admin/merchants/" + tenant + "/suspend", null));

        register(tenant, "흙공방");
        assertEquals(409, register(tenant, "다른 이름").getStatusCode().value());
        assertEquals(200, status(operator, HttpMethod.PUT, "/api/admin/merchants/" + tenant, Map.of("name", "흙과 불")));
        Map<String, Object> listed = ((List<Map<String, Object>>) send(operator, HttpMethod.GET, "/api/admin/merchants", null)
                .getBody()).stream().filter(merchant -> tenant.equals(merchant.get("tenantId"))).findFirst().orElseThrow();
        assertEquals("흙과 불", listed.get("name"));
        assertEquals("ACTIVE", listed.get("status"));
        assertEquals(List.of("MERCHANT_REGISTERED", "MERCHANT_RENAMED"), jdbc.queryForList("""
                select action from security_audit_events
                where resource_type = 'MERCHANT' and resource_id = ? and outcome = 'GRANTED' order by created_at
                """, String.class, tenant));
    }

    @Test
    void simultaneousRegistrationsKeepTheFirstName() throws Exception {
        List<Integer> statuses = together(6, i -> register(tenant, "공방 " + i).getStatusCode().value())
                .stream().sorted().toList();

        assertEquals(List.of(201, 409, 409, 409, 409, 409), statuses);
    }

    @Test
    void merchantsWithoutAPaymentAccountTakeFreeBookingsOnly() {
        register(tenant, "흙공방");
        putOffering(server, "pottery", "도자기 클래스");
        Map<String, Object> paid = slot("pottery");

        assertInvalid(putSlot(server, SLOT, paid), "unitPrice");
        assertEquals(400, status(manager, HttpMethod.PUT, "/api/admin/slots/" + SLOT, paid));
        // 팔지 않는 동안에는 금액을 미리 적어 둘 수 있다.
        assertEquals(201, putSlot(server, SLOT, with(paid, "status", "CLOSED")).getStatusCode().value());
        assertInvalid(putSlot(server, SLOT, with(paid, "status", "OPEN")), "unitPrice");

        assertEquals(200, putSlot(server, SLOT, free(paid)).getStatusCode().value());
        String bookingId = id(book(server, booking("customer-1", 1)));
        String page = page(checkout(server, bookingId));
        assertEquals("흙공방", onPage(HttpMethod.GET, page + "/booking", null).getBody().get("merchantName"));
        ResponseEntity<Map> confirmed = enterContact(page);
        assertEquals("CONFIRMED", confirmed.getBody().get("status"));
        assertEquals("흙공방", confirmed.getBody().get("merchantName"));

        // 유료 시간이 이미 열려 있더라도 결제 링크는 만들지 않는다.
        jdbc.update("update products set price = 35000 where id = ?", productId(SLOT));
        assertProblem(checkout(server, id(book(server, booking("customer-2", 1)))), 503, "PAYMENT_NOT_CONFIGURED");
        assertEquals(0, count("select count(*) from toss_payment_intents where merchant_id = ?", tenant));
    }

    @Test
    void theOperatorKeepsTakingPaidBookings() {
        String own = key(OPERATOR, ApiKeyKind.SERVER, Set.of(ApiScope.values()));
        String slotId = "slot-" + runId;
        putOffering(own, "pottery", "도자기 클래스");
        assertEquals(201, putSlot(own, slotId, slot("pottery")).getStatusCode().value());

        String bookingId = id(book(own, Map.of("slotId", slotId, "quantity", 1, "customer", Map.of("reference", "customer-1"))));
        Map<String, Object> shown = onPage(HttpMethod.GET, page(checkout(own, bookingId)) + "/booking", null).getBody();
        assertEquals("AWAITING_PAYMENT", shown.get("status"));
        assertFalse(shown.containsKey("merchantName"));

        Map<String, Object> me = body(operator, HttpMethod.GET, "/api/me", null);
        assertNull(me.get("merchant"));
        assertTrue(me.get("user") != null);
        assertEquals(200, status(operator, HttpMethod.GET, "/api/admin/operations/queues", null));
    }

    private Map<String, Object> free(Map<String, Object> slot) {
        return with(slot, "unitPrice", Map.of("amount", 0, "currency", "KRW"));
    }

    private ResponseEntity<Object> register(String tenantId, String name) {
        return send(operator, HttpMethod.POST, "/api/admin/merchants", Map.of("tenantId", tenantId, "name", name));
    }

    private int status(String token, HttpMethod method, String path, Object body) {
        return send(token, method, path, body).getStatusCode().value();
    }

    private Map<String, Object> body(String token, HttpMethod method, String path, Object body) {
        ResponseEntity<Object> response = send(token, method, path, body);
        assertTrue(response.getStatusCode().is2xxSuccessful(), () -> path + " " + response);
        return (Map<String, Object>) response.getBody();
    }

    private ResponseEntity<Object> send(String token, HttpMethod method, String path, Object body) {
        // 문자열로 넘기면 %61의 %를 한 번 더 바꿔 보낸다.
        return rest.exchange(URI.create(rest.getRootUri() + path), method, json(token, body), Object.class);
    }
}
