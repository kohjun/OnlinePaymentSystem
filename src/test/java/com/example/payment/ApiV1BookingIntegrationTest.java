package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.scheduler.BookingExpiryJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v1 2단계: 동시 요청에서 정원을 넘지 않고, 같은 멱등키가 예약을 하나만 만들어야 한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiV1BookingIntegrationTest extends ApiV1IntegrationTestSupport {

    private static final String SLOT = "slot-1";
    /** 테스트의 마켓플레이스 요청은 이 고객으로 로그인한 것으로 처리된다. */
    private static final String MARKETPLACE_CUSTOMER = "CUST-1049";

    @Autowired private BookingService bookings;
    @Autowired private InventoryHoldService holds;
    @Autowired private ResourceReservationService resources;

    private String agent;
    private OffsetDateTime startsAt;

    @BeforeEach
    void registerSlot() {
        agent = agentKey();
        assertEquals(201, putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        startsAt = OffsetDateTime.parse((String) slot("pottery").get("startsAt"));
        assertEquals(201, putSlot(server, SLOT, openSlot(startsAt)).getStatusCode().value());
    }

    // 선점

    @Test
    void bookingHoldsStockAndReportsWhatWasHeld() {
        Instant before = Instant.now();
        var created = book(agent, booking("cust-1", 2));

        assertEquals(201, created.getStatusCode().value(), () -> String.valueOf(created.getBody()));
        Map<String, Object> body = created.getBody();
        String bookingId = id(created);
        assertTrue(bookingId.matches("bkg_[0-9A-Z]{26}"), bookingId);
        assertEquals("/api/v1/bookings/" + bookingId, created.getHeaders().getFirst(HttpHeaders.LOCATION));
        assertNull(created.getHeaders().getFirst("Idempotency-Replayed"));
        assertEquals(Set.of("bookingId", "status", "slot", "quantity", "totalPrice", "customer", "expiresAt",
                "nextAction", "createdAt", "updatedAt"), body.keySet());
        assertEquals("HELD", body.get("status"));
        assertEquals(Map.of("slotId", SLOT, "offeringId", "pottery", "title", "도자기 클래스",
                "startsAt", format(startsAt), "endsAt", format(startsAt.plusHours(2))), body.get("slot"));
        assertEquals(2, body.get("quantity"));
        assertEquals(Map.of("amount", 70000, "currency", "KRW"), body.get("totalPrice"));
        assertEquals(Map.of("reference", "cust-1"), body.get("customer"));
        assertEquals(Map.of("type", "CREATE_CHECKOUT", "actor", "AGENT", "message", "결제 링크를 만들어 고객에게 보여주세요."),
                body.get("nextAction"));
        assertEquals(time(body, "createdAt").plus(10, ChronoUnit.MINUTES), time(body, "expiresAt"));
        assertFalse(time(body, "createdAt").isBefore(before.truncatedTo(ChronoUnit.MICROS)));
        assertEquals(body, get("/bookings/" + bookingId, agent).getBody());
        assertStock(SLOT, 10, 8, 2);
        assertEquals("BOOKING", jdbc.queryForObject(
                "select origin from inventory_reservations where reservation_id = ?", String.class, bookingId));
    }

    @Test
    void refundDeadlineIsShownAndHoldMinutesAreHonored() {
        changeSlot("refundableUntil", format(startsAt.minusDays(1)));

        Map<String, Object> body = book(agent, with(booking("cust-1", 1), "holdMinutes", 30)).getBody();

        assertEquals(format(startsAt.minusDays(1)), body.get("refundableUntil"));
        assertEquals(time(body, "createdAt").plus(30, ChronoUnit.MINUTES), time(body, "expiresAt"));
    }

    @Test
    void concurrentCustomersNeverExceedCapacity() throws Exception {
        var responses = together(30, i -> book(agent, booking("cust-" + i, 1)));

        // 잠깐 재고가 어긋나 보인 요청은 매진이 아니라 재시도로 답한다. 같은 요청을 다시 보내면 남은 자리가 모두 찬다.
        Set<Integer> statuses = responses.stream().map(response -> response.getStatusCode().value())
                .collect(Collectors.toSet());
        assertTrue(Set.of(201, 409, 503).containsAll(statuses), statuses::toString);
        long booked = responses.stream().filter(response -> response.getStatusCode().value() == 201).count();
        assertTrue(booked <= 10, () -> "booked=" + booked);
        responses.stream().filter(response -> response.getStatusCode().value() == 409)
                .forEach(response -> assertProblem(response, 409, "SOLD_OUT"));
        for (long i = booked; i < 10; i++) {
            assertEquals(201, book(agent, booking("late-" + i, 1)).getStatusCode().value());
        }
        assertProblem(book(agent, booking("too-late", 1)), 409, "SOLD_OUT");
        assertStock(SLOT, 10, 0, 10);
        assertEquals(10, count("select sum(quantity) from bookings where tenant_id = ?", tenant));
    }

    @Test
    void bookingReleaseAndCapacityChangesAtOnceKeepTheStockConsistent() throws Exception {
        var statuses = together(24, i -> {
            if (i % 6 == 0) {
                return putSlot(server, SLOT, with(openSlot(startsAt), "capacity", 10 + i)).getStatusCode().value();
            }
            var created = book(agent, booking("cust-" + i, 2));
            return created.getStatusCode().value() == 201 && i % 2 == 0
                    ? release(agent, id(created)).getStatusCode().value()
                    : created.getStatusCode().value();
        });

        assertTrue(Set.of(200, 201, 409, 503).containsAll(statuses), statuses::toString);
        int held = count("select coalesce(sum(quantity), 0) from bookings where tenant_id = ? and status = 'HELD'", tenant);
        int capacity = count("select total_quantity from inventory where product_id = ?", productId(SLOT));
        assertTrue(held <= capacity, () -> held + " > " + capacity);
        assertStock(SLOT, capacity, capacity - held, held);
    }

    @Test
    void seatsTakenByAnUnfinishedHoldAreNotReportedAsSoldOut() {
        String stock = "inventory:" + productId(SLOT);
        resources.reserveResource(stock, 10, Duration.ofMinutes(1), "IN-FLIGHT-" + runId);
        String key = newKey();

        assertProblem(book(agent, key, booking("cust-1", 1)), 503, "RESERVATION_INFRASTRUCTURE_UNAVAILABLE");

        resources.releaseResource(stock, 10, "IN-FLIGHT-" + runId);
        assertEquals(201, book(agent, key, booking("cust-1", 1)).getStatusCode().value());
        assertStock(SLOT, 10, 9, 1);
    }

    @Test
    void soldOutTellsHowManySeatsAreLeft() {
        assertEquals(201, book(agent, booking("cust-1", 8)).getStatusCode().value());

        var tooMany = book(agent, booking("cust-2", 3));
        assertProblem(tooMany, 409, "SOLD_OUT");
        assertEquals(2, tooMany.getBody().get("availableQuantity"));
        assertEquals("START_OVER", ((Map<?, ?>) tooMany.getBody().get("nextAction")).get("type"));

        assertEquals(201, book(agent, booking("cust-2", 2)).getStatusCode().value());
        var none = book(agent, booking("cust-3", 1));
        assertProblem(none, 409, "SOLD_OUT");
        assertEquals(0, none.getBody().get("availableQuantity"));
    }

    @Test
    void bookingSurvivesLossOfTheRedisStock() {
        assertEquals(201, book(agent, booking("cust-1", 4)).getStatusCode().value());
        redis.delete("inventory:" + productId(SLOT));

        assertEquals(201, book(agent, booking("cust-2", 1)).getStatusCode().value());

        assertStock(SLOT, 10, 5, 5);
    }

    @Test
    void redisFailureIsRetryableWithTheSameKey() {
        String stock = "inventory:" + productId(SLOT);
        redis.delete(stock);
        redis.opsForValue().set(stock, "broken");
        String key = newKey();

        var failed = book(agent, key, booking("cust-1", 1));

        assertProblem(failed, 503, "RESERVATION_INFRASTRUCTURE_UNAVAILABLE");
        assertEquals(true, failed.getBody().get("retryable"));
        assertEquals(0, count("select count(*) from bookings where tenant_id = ?", tenant));

        redis.delete(stock);
        assertEquals(201, book(agent, key, booking("cust-1", 1)).getStatusCode().value());
        assertStock(SLOT, 10, 9, 1);
    }

    // 멱등성

    @Test
    void sameKeyReturnsTheFirstResponseEvenAfterRelease() {
        String key = newKey();
        var first = book(agent, key, booking("cust-1", 2));
        assertEquals(200, release(agent, id(first)).getStatusCode().value());

        var replayed = book(agent, key, booking("cust-1", 2));

        assertEquals(201, replayed.getStatusCode().value());
        assertEquals("true", replayed.getHeaders().getFirst("Idempotency-Replayed"));
        assertEquals(first.getHeaders().getFirst(HttpHeaders.LOCATION), replayed.getHeaders().getFirst(HttpHeaders.LOCATION));
        assertEquals(first.getBody(), replayed.getBody());
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void concurrentRequestsWithOneKeyCreateOneBooking() throws Exception {
        String key = newKey();
        var responses = together(12, i -> book(agent, key, booking("cust-1", 1)));

        Set<String> ids = responses.stream().filter(response -> response.getStatusCode().value() == 201)
                .map(this::id).collect(Collectors.toSet());
        assertEquals(1, ids.size());
        assertEquals(1, responses.stream().filter(response -> response.getStatusCode().value() == 201
                && response.getHeaders().getFirst("Idempotency-Replayed") == null).count());
        responses.stream().filter(response -> response.getStatusCode().value() != 201).forEach(response -> {
            assertProblem(response, 409, "IDEMPOTENCY_IN_PROGRESS");
            assertEquals(true, response.getBody().get("retryable"));
        });
        assertEquals(1, count("select count(*) from bookings where tenant_id = ?", tenant));
        assertStock(SLOT, 10, 9, 1);
    }

    @Test
    void keyCannotBeReusedForAnotherRequestOrByAnotherAgent() {
        String key = newKey();
        assertEquals(201, book(agent, key, booking("cust-1", 1)).getStatusCode().value());

        assertProblem(book(agent, key, booking("cust-1", 2)), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertProblem(book(agent, key, booking("cust-2", 1)), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertProblem(book(agent, key, with(booking("cust-1", 1), "holdMinutes", 20)), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertProblem(book(agentKey(), key, booking("cust-1", 1)), 409, "IDEMPOTENCY_KEY_CONFLICT");
        // 기본값을 직접 적은 요청은 같은 요청이다.
        assertEquals("true", book(agent, key, with(booking("cust-1", 1), "holdMinutes", 10))
                .getHeaders().getFirst("Idempotency-Replayed"));
        assertStock(SLOT, 10, 9, 1);
    }

    @Test
    void failedRequestsAndOtherTenantsDoNotUseUpAKey() {
        String key = newKey();
        assertProblem(book(agent, key, with(booking("cust-1", 1), "slotId", "missing")), 404, "SLOT_NOT_FOUND");
        assertEquals(201, book(agent, key, booking("cust-1", 1)).getStatusCode().value());

        assertProblem(book(otherServer, key, booking("cust-1", 1)), 404, "SLOT_NOT_FOUND");
    }

    @Test
    void keyIsForgottenAfterADay() {
        String key = newKey();
        String first = id(book(agent, key, booking("cust-1", 1)));
        jdbc.update("update booking_idempotency_keys set expires_at = now() where tenant_id = ?", tenant);

        var second = book(agent, key, booking("cust-2", 1));
        assertEquals(201, second.getStatusCode().value());
        assertNotEquals(first, id(second));
        assertEquals(1, count("select count(*) from booking_idempotency_keys where tenant_id = ? and expires_at > now()", tenant));

        jdbc.update("update booking_idempotency_keys set expires_at = now() where tenant_id = ?", tenant);
        new BookingExpiryJob(bookings).deleteExpiredIdempotencyKeys();
        assertEquals(0, count("select count(*) from booking_idempotency_keys where tenant_id = ?", tenant));
    }

    // 거절

    @Test
    void oneCustomerHoldsOneBookingPerSlot() throws Exception {
        changeSlot("capacity", 1);

        // 자리가 하나뿐이어도 같은 고객에게는 매진이 아니라 이미 잡았다고 답한다.
        var responses = together(6, i -> book(agent, booking("cust-1", 1)));

        assertEquals(1, responses.stream().filter(response -> response.getStatusCode().value() == 201).count());
        String existing = jdbc.queryForObject("select booking_id from bookings where tenant_id = ?", String.class, tenant);
        responses.stream().filter(response -> response.getStatusCode().value() != 201).forEach(response -> {
            assertProblem(response, 409, "DUPLICATE_ACTIVE_BOOKING");
            assertEquals(existing, response.getBody().get("existingBookingId"));
        });

        var fromOtherAgent = book(agentKey(), booking("cust-1", 1));
        assertProblem(fromOtherAgent, 409, "DUPLICATE_ACTIVE_BOOKING");
        assertFalse(fromOtherAgent.getBody().containsKey("existingBookingId"));
        assertEquals(existing, book(server, booking("cust-1", 1)).getBody().get("existingBookingId"));

        assertEquals(200, release(agent, existing).getStatusCode().value());
        assertEquals(201, book(agent, booking("cust-1", 1)).getStatusCode().value());
    }

    @Test
    void priceThatDiffersFromWhatTheCustomerWasToldIsRejected() {
        var changed = book(agent, with(booking("cust-1", 2), "expectedTotal", Map.of("amount", 60000, "currency", "KRW")));

        assertProblem(changed, 409, "PRICE_CHANGED");
        assertEquals(Map.of("amount", 70000, "currency", "KRW"), changed.getBody().get("actualTotal"));
        assertStock(SLOT, 10, 10, 0);
        assertEquals(201, book(agent, with(booking("cust-1", 2), "expectedTotal",
                Map.of("amount", 70000, "currency", "KRW"))).getStatusCode().value());
    }

    @Test
    void closedAndFinishedSlotsAreNotSold() {
        changeSlot("status", "CLOSED");
        assertProblem(book(agent, booking("cust-1", 1)), 409, "SLOT_NOT_OPEN");

        changeSlot("salesEndAt", format(OffsetDateTime.now(SEOUL).minusMinutes(1)));
        assertProblem(book(agent, booking("cust-1", 1)), 409, "SLOT_NOT_OPEN");
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void quantityIsLimitedPerBooking() {
        changeSlot("maxQuantityPerBooking", 2);

        assertInvalid(book(agent, booking("cust-1", 3)), "quantity");
        assertEquals(201, book(agent, booking("cust-1", 2)).getStatusCode().value());
    }

    @Test
    void invalidRequestsNameEveryBadField() {
        Map<String, Object> bad = new HashMap<>(Map.of("slotId", "bad id", "quantity", 101, "unitIds", List.of("A-1"),
                "customer", Map.of("reference", "hong@example.com"), "holdMinutes", 4,
                "expectedTotal", Map.of("amount", -1, "currency", "USD")));

        var response = book(agent, bad);

        assertProblem(response, 400, "VALIDATION_FAILED");
        assertEquals(Set.of("slotId", "quantity", "unitIds", "customer.reference", "holdMinutes",
                "expectedTotal.amount", "expectedTotal.currency"), ((Map<?, ?>) response.getBody().get("errors")).keySet());
        assertInvalid(book(agent, with(booking("cust-1", 1), "phone", "010")), "phone");
        assertProblem(call(HttpMethod.POST, "/bookings", agent, booking("cust-1", 1)), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertInvalid(book(agent, "short", booking("cust-1", 1)), "Idempotency-Key");
        assertInvalid(book(agent, "has space in it", booking("cust-1", 1)), "Idempotency-Key");
    }

    // 권한

    @Test
    void readOnlyKeysCannotBookAndWriteOnlyKeysCannotRead() {
        String reader = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.BOOKINGS_READ));
        String writer = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.BOOKINGS_WRITE));

        assertProblem(book(reader, booking("cust-1", 1)), 403, "ACCESS_DENIED");
        String bookingId = id(book(writer, booking("cust-1", 1)));
        assertProblem(release(reader, bookingId), 403, "ACCESS_DENIED");
        assertProblem(get("/bookings/" + bookingId, writer), 403, "ACCESS_DENIED");
        assertProblem(get("/bookings", writer), 403, "ACCESS_DENIED");
        assertProblem(call(HttpMethod.POST, "/bookings", null, booking("cust-1", 1)), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void bookingsOfOthersLookMissing() {
        String bookingId = id(book(agent, booking("cust-1", 1)));

        for (String stranger : List.of(agentKey(), otherServer)) {
            assertProblem(get("/bookings/" + bookingId, stranger), 404, "BOOKING_NOT_FOUND");
            assertProblem(release(stranger, bookingId), 404, "BOOKING_NOT_FOUND");
            assertEquals(List.of(), ids(get("/bookings", stranger)));
        }
        assertProblem(get("/bookings/bkg_" + "0".repeat(26), agent), 404, "BOOKING_NOT_FOUND");
        assertEquals(200, get("/bookings/" + bookingId, server).getStatusCode().value());
        assertEquals(200, release(server, bookingId).getStatusCode().value());
    }

    @Test
    void marketplaceCustomerWithTheSameNameCannotReachTheHold() {
        String bookingId = id(book(agent, booking(MARKETPLACE_CUSTOMER, 1)));

        HttpHeaders customer = headers(null);
        customer.set("X-EverySale-Roles", "CUSTOMER");
        assertEquals(403, rest.exchange("/api/reservations/" + bookingId, HttpMethod.GET,
                new HttpEntity<>(customer), Map.class).getStatusCode().value());
        assertEquals(403, rest.exchange("/api/reservations/" + bookingId + "?customerId=" + MARKETPLACE_CUSTOMER,
                HttpMethod.DELETE, new HttpEntity<>(customer), String.class).getStatusCode().value());
        assertStock(SLOT, 10, 9, 1);
    }

    // 해제

    @Test
    void releaseReturnsTheSeatsOnce() throws Exception {
        String bookingId = id(book(agent, booking("cust-1", 3)));

        var responses = together(5, i -> release(agent, bookingId));

        responses.forEach(response -> {
            assertEquals(200, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
            assertEquals("RELEASED", response.getBody().get("status"));
            assertFalse(response.getBody().containsKey("expiresAt"));
            assertEquals("NONE", ((Map<?, ?>) response.getBody().get("nextAction")).get("type"));
        });
        assertStock(SLOT, 10, 10, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAYMENT_PROCESSING", "CONFIRMED"})
    void bookingBeingPaidCannotBeReleased(String status) {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        jdbc.update("update bookings set status = ? where booking_id = ?", status, bookingId);

        var response = release(agent, bookingId);

        assertProblem(response, 409, "INVALID_BOOKING_STATE");
        assertEquals(status, response.getBody().get("bookingStatus"));
        assertStock(SLOT, 10, 9, 1);
    }

    @Test
    void bookedTimeCanChangeOnlyAfterReleaseAndOldBookingKeepsItsTime() {
        String bookingId = id(book(agent, booking("cust-1", 1)));
        Map<String, Object> moved = openSlot(startsAt.plusDays(1));

        assertProblem(putSlot(server, SLOT, moved), 409, "SLOT_HAS_BOOKINGS");
        release(agent, bookingId);
        assertEquals(200, putSlot(server, SLOT, moved).getStatusCode().value());

        assertEquals(format(startsAt), ((Map<?, ?>) get("/bookings/" + bookingId, agent).getBody().get("slot")).get("startsAt"));
    }

    // 만료

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void lapsedBookingIsExpiredAndSeatsReturn(boolean holdAlreadyReleased) {
        String bookingId = id(book(agent, booking("cust-1", 4)));
        Instant deadline = lapse(bookingId);
        if (holdAlreadyReleased) {
            // 재고 대사 작업이 만료 작업보다 먼저 선점을 푼 경우
            holds.release(bookingId, "CANCELLED");
        }

        // 만료 작업이 돌기 전에도 만료로 보인다.
        Map<String, Object> before = get("/bookings/" + bookingId, agent).getBody();
        assertEquals("EXPIRED", before.get("status"));
        assertEquals("START_OVER", ((Map<?, ?>) before.get("nextAction")).get("type"));
        assertFalse(before.containsKey("expiresAt"));
        assertEquals(deadline, time(before, "updatedAt"));

        new BookingExpiryJob(bookings).releaseLapsedHolds();

        assertEquals("EXPIRED", jdbc.queryForObject("select status from bookings where booking_id = ?", String.class, bookingId));
        assertEquals(before, get("/bookings/" + bookingId, agent).getBody());
        assertStock(SLOT, 10, 10, 0);
        assertEquals(before, release(agent, bookingId).getBody());
    }

    @Test
    void lapsedSeatsCanBeBookedWithoutWaitingForTheJob() {
        String lapsed = id(book(agent, booking("cust-1", 10)));
        lapse(lapsed);

        assertEquals(201, book(agent, booking("cust-1", 10)).getStatusCode().value());

        assertEquals("EXPIRED", get("/bookings/" + lapsed, agent).getBody().get("status"));
        assertStock(SLOT, 10, 0, 10);
    }

    @Test
    void oneBrokenBookingDoesNotStopTheOthersFromExpiring() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ids.add(id(book(agent, booking("cust-" + i, 1))));
        }
        ids.sort(null);
        ids.forEach(this::lapse);
        // 결제가 확정된 선점은 만료로 풀 수 없다.
        jdbc.update("update inventory_reservations set status = 'CONFIRMED' where reservation_id = ?", ids.get(0));
        try {
            bookings.expireLapsed();

            assertEquals(List.of("HELD", "EXPIRED", "EXPIRED"), ids.stream().map(id -> jdbc.queryForObject(
                    "select status from bookings where booking_id = ?", String.class, id)).toList());
        } finally {
            jdbc.update("update inventory_reservations set status = 'RESERVED' where reservation_id = ?", ids.get(0));
            bookings.expireLapsed();
        }
        assertStock(SLOT, 10, 10, 0);
    }

    // 목록

    @Test
    void listIsNewestFirstAndFiltered() {
        assertEquals(201, putSlot(server, "slot-2", slot("pottery")).getStatusCode().value());
        String first = id(book(agent, booking("cust-1", 1)));
        String second = id(book(agent, with(booking("cust-1", 1), "slotId", "slot-2")));
        String third = id(book(server, booking("cust-2", 1)));
        String fourth = id(book(agent, booking("cust-3", 1)));
        release(agent, second);
        lapse(fourth);

        assertEquals(List.of(third, second, first, fourth), ids(get("/bookings", server)));
        assertEquals(List.of(second, first, fourth), ids(get("/bookings", agent)));
        assertEquals(List.of(second, first), ids(get("/bookings?customerReference=cust-1", server)));
        assertEquals(List.of(second), ids(get("/bookings?slotId=slot-2", server)));
        assertEquals(List.of(third, first), ids(get("/bookings?status=HELD", server)));
        assertEquals(List.of(second), ids(get("/bookings?status=RELEASED", server)));
        assertEquals(List.of(fourth), ids(get("/bookings?status=EXPIRED", server)));
        assertEquals(List.of(), ids(get("/bookings?status=CONFIRMED", server)));
        assertEquals(List.of(), ids(get("/bookings?cancellationStatus=PROCESSING", server)));
        assertEquals(get("/bookings/" + third, server).getBody(),
                ((List<?>) get("/bookings?customerReference=cust-2", server).getBody().get("items")).get(0));
    }

    @Test
    void pagesFollowEachOtherWithoutGapsEvenAtTheSameInstant() {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            expected.add(id(book(agent, booking("cust-" + i, 1))));
        }
        jdbc.update("update bookings set created_at = (select min(created_at) from bookings where tenant_id = ?) where tenant_id = ?",
                tenant, tenant);
        expected.sort((left, right) -> right.compareTo(left));

        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            var page = get("/bookings?limit=2" + (cursor != null ? "&cursor=" + cursor : ""), agent);
            seen.addAll(ids(page));
            cursor = (String) page.getBody().get("nextCursor");
            pages++;
        } while (cursor != null && pages < 10);

        assertEquals(expected, seen);
        assertEquals(3, pages);
    }

    @ParameterizedTest
    @CsvSource({"status=held, status", "cancellationStatus=DONE, cancellationStatus", "limit=0, limit", "limit=51, limit",
            "cursor=nonsense, cursor", "customerReference=a b, customerReference", "slotId=-bad, slotId"})
    void badListConditionsAreNamed(String query, String field) {
        assertInvalid(get("/bookings?" + query, agent), field);
    }

    private Map<String, Object> openSlot(OffsetDateTime start) {
        return with(at(slot("pottery"), start), "maxQuantityPerBooking", 10);
    }

    private void changeSlot(String field, Object value) {
        var changed = putSlot(server, SLOT, with(openSlot(startsAt), field, value));
        assertEquals(200, changed.getStatusCode().value(), () -> String.valueOf(changed.getBody()));
    }

    private String agentKey() {
        return key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.BOOKINGS_READ, ApiScope.BOOKINGS_WRITE));
    }

    private Map<String, Object> booking(String customerReference, int quantity) {
        return Map.of("slotId", SLOT, "quantity", quantity, "customer", Map.of("reference", customerReference));
    }

    private String newKey() {
        return UUID.randomUUID().toString();
    }

    private ResponseEntity<Map> book(String key, Map<String, Object> body) {
        return book(key, newKey(), body);
    }

    private ResponseEntity<Map> book(String key, String idempotencyKey, Map<String, Object> body) {
        HttpHeaders headers = headers(key);
        headers.set("Idempotency-Key", idempotencyKey);
        return rest.exchange("/api/v1/bookings", HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> release(String key, String bookingId) {
        return call(HttpMethod.POST, "/bookings/" + bookingId + "/release", key, null);
    }

    private String id(ResponseEntity<Map> response) {
        assertEquals(201, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
        return (String) response.getBody().get("bookingId");
    }

    private List<String> ids(ResponseEntity<Map> page) {
        assertEquals(200, page.getStatusCode().value(), () -> String.valueOf(page.getBody()));
        return ((List<Map<String, Object>>) page.getBody().get("items")).stream()
                .map(item -> (String) item.get("bookingId")).toList();
    }

    private Instant time(Map<String, Object> booking, String field) {
        return OffsetDateTime.parse((String) booking.get(field)).toInstant();
    }

    /** 한 시간 전에 만들어 1분 전에 기한이 지난 예약으로 바꾼다. */
    private Instant lapse(String bookingId) {
        jdbc.update("""
                update bookings set created_at = now() - interval '1 hour', updated_at = now() - interval '1 hour',
                    expires_at = date_trunc('second', now()) - interval '1 minute' where booking_id = ?
                """, bookingId);
        return jdbc.queryForObject("select expires_at from bookings where booking_id = ?", OffsetDateTime.class, bookingId)
                .toInstant();
    }
}
