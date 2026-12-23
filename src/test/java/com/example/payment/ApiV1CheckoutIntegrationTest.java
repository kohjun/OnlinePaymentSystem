package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.TossIntentStateWriter;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v1 3단계: 결제 링크와 결제 페이지. 승인 이후는 {@link ApiV1CheckoutPaymentIntegrationTest}가 검증한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiV1CheckoutIntegrationTest extends ApiV1IntegrationTestSupport {

    @Autowired private BookingService bookings;
    @Autowired private InventoryHoldService holds;
    @Autowired private TossIntentStateWriter paymentIntents;
    @Autowired private TossPaymentsProperties tossProperties;

    private String agent;
    private OffsetDateTime startsAt;

    @BeforeEach
    void registerSlot() {
        agent = agentKey();
        assertEquals(201, putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        assertEquals(201, putSlot(server, SLOT, slot("pottery")).getStatusCode().value());
        startsAt = OffsetDateTime.parse((String) slot("pottery").get("startsAt"));
    }

    // 결제 링크

    @Test
    void checkoutReturnsOneLinkUntilTheDeadline() throws Exception {
        Map<String, Object> held = book(agent, booking("cust-1", 2)).getBody();
        String bookingId = (String) held.get("bookingId");

        var responses = together(5, i -> checkout(agent, bookingId));

        Map<String, Object> body = responses.get(0).getBody();
        responses.forEach(response -> {
            assertEquals(200, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
            assertEquals(body, response.getBody());
        });
        assertEquals("AWAITING_PAYMENT", body.get("status"));
        String url = (String) ((Map<?, ?>) body.get("checkout")).get("url");
        assertTrue(url.matches(rest.getRootUri() + "/pay/[A-Za-z0-9]{32}"), url);
        OffsetDateTime deadline = OffsetDateTime.parse((String) held.get("expiresAt"));
        assertEquals(held.get("expiresAt"), body.get("expiresAt"));
        Map<?, ?> next = (Map<?, ?>) body.get("nextAction");
        assertEquals("PAY", next.get("type"));
        assertEquals("CUSTOMER", next.get("actor"));
        assertEquals("고객이 " + deadline.getHour() + "시"
                + (deadline.getMinute() == 0 ? "" : " " + deadline.getMinute() + "분")
                + "까지 결제 링크에서 직접 결제해야 합니다.", next.get("message"));
        assertEquals(15, body.get("pollAfterSeconds"));
        assertEquals(body, get("/bookings/" + bookingId, agent).getBody());
        assertStock(SLOT, 10, 8, 2);
        assertEquals(1, count("select count(*) from toss_payment_intents where inventory_reservation_id = ?", bookingId));
    }

    @Test
    void onlyKeysThatCanSeeTheBookingCanMakeALink() {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        String readOnly = key(tenant, ApiKeyKind.SERVER, Set.of(ApiScope.BOOKINGS_READ));

        assertProblem(checkout(agentKey(), bookingId), 404, "BOOKING_NOT_FOUND");
        assertProblem(checkout(otherServer, bookingId), 404, "BOOKING_NOT_FOUND");
        assertProblem(checkout(readOnly, bookingId), 403, "ACCESS_DENIED");
        assertProblem(checkout(null, bookingId), 401, "AUTHENTICATION_REQUIRED");
        assertEquals(200, checkout(server, bookingId).getStatusCode().value());
    }

    @Test
    void lapsedBookingGetsNoLink() {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        lapse(bookingId);

        for (int i = 0; i < 2; i++) {
            var response = checkout(agent, bookingId);
            assertProblem(response, 409, "BOOKING_EXPIRED");
            assertEquals("EXPIRED", response.getBody().get("bookingStatus"));
            assertEquals("START_OVER", ((Map<?, ?>) response.getBody().get("nextAction")).get("type"));
            bookings.expireLapsed();
        }
        assertStock(SLOT, 10, 10, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAYMENT_PROCESSING", "CONFIRMED", "PAYMENT_FAILED", "RELEASED"})
    void finishedBookingGetsNoLink(String status) {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        jdbc.update("update bookings set status = ? where booking_id = ?", status, bookingId);

        var response = checkout(agent, bookingId);

        assertProblem(response, 409, "INVALID_BOOKING_STATE");
        assertEquals(status, response.getBody().get("bookingStatus"));
    }

    @Test
    void missingPaymentKeyIsReportedBeforeTheLinkIsMade() {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        String configured = tossProperties.getClientKey();
        tossProperties.setClientKey("");
        try {
            var response = checkout(agent, bookingId);
            assertProblem(response, 503, "PAYMENT_NOT_CONFIGURED");
            // 다시 불러도 소용없으므로 재시도하라고 하지 않는다.
            assertEquals(false, response.getBody().get("retryable"));
            assertNull(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        } finally {
            tossProperties.setClientKey(configured);
        }
        assertEquals("HELD", get("/bookings/" + bookingId, agent).getBody().get("status"));
        assertEquals(200, checkout(agent, bookingId).getStatusCode().value());
    }

    // 결제 전 종료

    @Test
    void releasedLinkCannotBePaid() {
        String bookingId = id(book(agent, booking("cust-1", 2)));
        String page = page(checkout(agent, bookingId));

        assertEquals("RELEASED", release(agent, bookingId).getBody().get("status"));

        assertStock(SLOT, 10, 10, 0);
        assertFalse(get("/bookings/" + bookingId, agent).getBody().containsKey("checkout"));
        assertEquals("RELEASED", onPage(HttpMethod.GET, page + "/booking", null).getBody().get("status"));
        assertProblem(enterContact(page), 409, "INVALID_BOOKING_STATE");
        assertEquals("CANCELLED", intent(bookingId).get("status"));
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void unpaidLinkExpiresWithTheBooking(boolean paymentClosedFirst) {
        String bookingId = id(book(agent, booking("cust-1", 2)));
        String page = page(checkout(agent, bookingId));
        if (paymentClosedFirst) {
            // 결제 의도의 만료 작업이 예약의 만료 작업보다 먼저 돈 경우
            paymentIntents.cancelReady((String) intent(bookingId).get("intent_id"));
        }
        lapse(bookingId);

        assertEquals("EXPIRED", onPage(HttpMethod.GET, page + "/booking", null).getBody().get("status"));
        assertProblem(enterContact(page), 409, "BOOKING_EXPIRED");
        assertEquals(List.of(bookingId), ids("EXPIRED"));
        assertEquals(List.of(), ids("AWAITING_PAYMENT"));

        bookings.expireLapsed();

        assertEquals("EXPIRED", jdbc.queryForObject("select status from bookings where booking_id = ?", String.class, bookingId));
        assertEquals("CANCELLED", intent(bookingId).get("status"));
        assertStock(SLOT, 10, 10, 0);
        assertEquals(201, book(agent, booking("cust-1", 4)).getStatusCode().value());
    }

    // 결제 페이지

    @Test
    void linkOpensThePageWithoutLeakingItsAddress() {
        String page = page(checkout(agent, id(book(agent, booking("cust-1", 1)))));

        ResponseEntity<String> html = rest.getForEntity(page, String.class);

        assertEquals(200, html.getStatusCode().value());
        assertTrue(html.getBody().contains("<title>예약 결제"), html.getBody());
        assertEquals("no-store", html.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        assertEquals("strict-origin", html.getHeaders().getFirst("Referrer-Policy"));
        assertEquals("noindex, nofollow", html.getHeaders().getFirst("X-Robots-Tag"));
    }

    @Test
    void contactIsStoredForTheMerchantOnly() {
        String bookingId = id(book(agent, booking("cust-1", 2)));
        String page = page(checkout(agent, bookingId));

        var saved = onPage(HttpMethod.POST, page + "/contact", Map.of("name", "  김고객 ", "phone", " +82 10-1234-5678 "));

        assertEquals(200, saved.getStatusCode().value(), () -> String.valueOf(saved.getBody()));
        assertEquals(Map.of("clientKey", tossProperties.getClientKey(), "orderId", intent(bookingId).get("order_id"),
                "orderName", "도자기 클래스", "amount", 70000), saved.getBody().get("payment"));
        assertEquals(Map.of("reference", "cust-1", "name", "김고객", "phone", "+82 10-1234-5678"),
                get("/bookings/" + bookingId, server).getBody().get("customer"));
        assertEquals(Map.of("reference", "cust-1"), get("/bookings/" + bookingId, agent).getBody().get("customer"));
        assertEquals(Map.of("reference", "cust-1"),
                ((List<Map<?, ?>>) get("/bookings", agent).getBody().get("items")).get(0).get("customer"));

        // 링크를 받은 다른 사람에게도 보이지 않는다.
        var shown = onPage(HttpMethod.GET, page + "/booking", null);
        assertEquals("no-store", shown.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        assertEquals(Map.of("status", "AWAITING_PAYMENT", "title", "도자기 클래스", "startsAt", format(startsAt),
                "endsAt", format(startsAt.plusHours(2)), "quantity", 2, "totalPrice", 70000,
                "expiresAt", get("/bookings/" + bookingId, agent).getBody().get("expiresAt")), shown.getBody());
    }

    @ParameterizedTest
    @CsvSource({"'', 010-1234-5678, name", "'   ', 010-1234-5678, name", "김고객, '', phone", "김고객, 전화 없음, phone",
            "김고객, 010-12, phone", "김고객, 010-1234-5678-9012-3456, phone"})
    void badContactIsNamed(String name, String phone, String field) {
        String page = page(checkout(agent, id(book(agent, booking("cust-1", 1)))));

        assertInvalid(onPage(HttpMethod.POST, page + "/contact", Map.of("name", name, "phone", phone)), field);
        assertInvalid(onPage(HttpMethod.POST, page + "/contact",
                Map.of("name", "김고객", "phone", "010-1234-5678", "amount", 1)), "amount");
    }

    @Test
    void unknownLinkIsNotFound() {
        String unknown = "/pay/" + "x".repeat(32);

        assertProblem(onPage(HttpMethod.GET, unknown + "/booking", null), 404, "BOOKING_NOT_FOUND");
        assertProblem(enterContact(unknown), 404, "BOOKING_NOT_FOUND");
        assertProblem(confirm(unknown, "order", 1), 404, "BOOKING_NOT_FOUND");
    }

    @Test
    void paymentThatDoesNotMatchTheBookingIsNotApproved() {
        String bookingId = id(book(agent, booking("cust-1", 2)));
        String other = id(book(agent, booking("cust-2", 2)));
        String page = page(checkout(agent, bookingId));
        checkout(agent, other);
        String orderId = (String) intent(bookingId).get("order_id");

        assertInvalid(confirm(page, orderId, 100), "paymentKey");
        assertInvalid(confirm(page, (String) intent(other).get("order_id"), 70000), "paymentKey");

        // 결제를 시작하지 않은 상태 그대로라 바른 결제로 다시 시도할 수 있다.
        for (String unpaid : List.of(bookingId, other)) {
            assertEquals("AWAITING_PAYMENT", get("/bookings/" + unpaid, agent).getBody().get("status"));
            assertEquals("READY", intent(unpaid).get("status"));
            assertNull(intent(unpaid).get("payment_key"));
        }
    }

    @Test
    void paymentAfterTheDeadlineIsNotApproved() {
        String bookingId = id(book(agent, booking("cust-1", 2)));
        String page = page(checkout(agent, bookingId));
        String orderId = (String) intent(bookingId).get("order_id");
        lapse(bookingId);
        jdbc.update("update toss_payment_intents set expires_at = now() - interval '1 minute' where order_id = ?", orderId);

        assertProblem(confirm(page, orderId, 70000), 409, "BOOKING_EXPIRED");

        assertNull(intent(bookingId).get("payment_key"));
        bookings.expireLapsed();
        assertStock(SLOT, 10, 10, 0);
    }

    // 무료 예약

    @Test
    void freeBookingIsConfirmedOnThePageWithoutPayment() throws Exception {
        String configured = tossProperties.getClientKey();
        tossProperties.setClientKey("");
        try {
            String bookingId = freeBooking();
            var link = checkout(agent, bookingId);
            assertTrue(String.valueOf(((Map<?, ?>) link.getBody().get("nextAction")).get("message"))
                    .endsWith("예약을 확정해야 합니다. 결제할 금액은 없습니다."));
            String page = page(link);

            var responses = together(4, i -> enterContact(page));

            assertEquals(1, responses.stream().filter(response -> response.getStatusCode().is2xxSuccessful()).count());
            responses.stream().filter(response -> !response.getStatusCode().is2xxSuccessful())
                    .forEach(response -> assertProblem(response, 409, "INVALID_BOOKING_STATE"));
            var shown = onPage(HttpMethod.GET, page + "/booking", null).getBody();
            assertEquals("CONFIRMED", shown.get("status"));
            assertFalse(shown.containsKey("payment"));
            Map<String, Object> confirmed = get("/bookings/" + bookingId, agent).getBody();
            assertEquals(Map.of("type", "NONE", "actor", "NOBODY", "message", "예약이 확정됐습니다."), confirmed.get("nextAction"));
            assertFalse(confirmed.containsKey("pollAfterSeconds"));
            assertStock(SLOT, 10, 8, 0);
            assertProblem(release(agent, bookingId), 409, "INVALID_BOOKING_STATE");
        } finally {
            tossProperties.setClientKey(configured);
        }
    }

    @Test
    void freeBookingThatOnlyConfirmedItsStockStillExpires() {
        String bookingId = freeBooking();
        checkout(agent, bookingId);
        // 재고를 확정한 뒤 예약을 저장하지 못한 경우. 재고 대사 작업이 선점만 확정한다.
        holds.confirm(bookingId, null, null);
        assertStock(SLOT, 10, 8, 0);
        lapse(bookingId);

        bookings.expireLapsed();

        assertEquals("EXPIRED", get("/bookings/" + bookingId, agent).getBody().get("status"));
        assertStock(SLOT, 10, 10, 0);
    }

    private String freeBooking() {
        var free = with(slot("pottery"), "unitPrice", Map.of("amount", 0, "currency", "KRW"));
        assertEquals(200, putSlot(server, SLOT, free).getStatusCode().value());
        return id(book(agent, booking("cust-1", 2)));
    }

    private ResponseEntity<Map> confirm(String page, String orderId, long amount) {
        return onPage(HttpMethod.POST, page + "/confirm",
                Map.of("paymentKey", "pay_test_" + runId, "orderId", orderId, "amount", amount));
    }

    private Map<String, Object> intent(String bookingId) {
        return jdbc.queryForMap("select * from toss_payment_intents where inventory_reservation_id = ?", bookingId);
    }

    private List<String> ids(String status) {
        return ((List<Map<String, Object>>) get("/bookings?status=" + status, agent).getBody().get("items")).stream()
                .map(item -> (String) item.get("bookingId")).toList();
    }
}
