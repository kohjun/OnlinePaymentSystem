package com.example.payment;

import com.example.payment.application.service.InventoryRestorationService;
import com.example.payment.application.service.RefundCoordinator;
import com.example.payment.application.service.RefundLedgerWriter;
import com.example.payment.application.service.RefundRecoveryService;
import com.example.payment.application.service.TossWebhookService;
import com.example.payment.application.service.booking.BookingCancellationService;
import com.example.payment.application.service.booking.BookingPaymentWriter;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.gateway.TossPaymentsGateway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.example.payment.FullCommerceTestcontainersSupport.CANCEL_REQUESTS;
import static com.example.payment.FullCommerceTestcontainersSupport.DROP_CANCEL_RESPONSE;
import static com.example.payment.FullCommerceTestcontainersSupport.FAIL_CANCEL;
import static com.example.payment.FullCommerceTestcontainersSupport.FAIL_LOOKUPS;
import static com.example.payment.FullCommerceTestcontainersSupport.TOSS_CANCEL_CALLS;
import static com.example.payment.FullCommerceTestcontainersSupport.TOSS_PAYMENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * v1 4단계: AGENT 키로는 어떤 순서로 호출해도 환불이 시작되지 않고, 승인한 환불은 중간에 끊겨도 한 번만 이뤄져야 한다.
 * 토스만 가짜 서버이고 결제와 환불은 실제 코드가 처리한다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.recovery.fixed-delay-ms=86400000",
        "app.temporal.task-queue=api-v1-cancellation",
        "payment.toss.webhook.enabled=true",
        "payment.toss.webhook.path-token=" + ApiV1CancellationIntegrationTest.WEBHOOK_TOKEN,
        "payment.toss.webhook.retry-fixed-delay-ms=86400000"
})
class ApiV1CancellationIntegrationTest extends ApiV1IntegrationTestSupport {

    static final String WEBHOOK_TOKEN = "booking-cancellation-webhook";
    private static final long TOTAL = 70000;

    @DynamicPropertySource
    static void commerce(DynamicPropertyRegistry registry) {
        FullCommerceTestcontainersSupport.registerCommerceProperties(registry);
    }

    @AfterAll
    static void stopToss() {
        FullCommerceTestcontainersSupport.stopTossStub();
    }

    @Autowired private BookingCancellationService cancellations;
    @Autowired private RefundRecoveryService recovery;
    @Autowired private RefundLedgerWriter refundLedger;
    @Autowired private TossPaymentsGateway toss;
    @Autowired private TossWebhookService webhooks;
    @Autowired private BookingPaymentWriter bookingPayments;
    @Autowired private TransactionTemplate transactions;
    @MockitoSpyBean private RefundCoordinator refunds;
    @MockitoSpyBean private InventoryRestorationService restoration;

    private String agent;
    /** 취소를 요청할 수만 있는 사업자 서버의 키 */
    private String clerk;

    @BeforeEach
    void openSlot() {
        FullCommerceTestcontainersSupport.resetTossStub();
        agent = key(tenant, ApiKeyKind.AGENT,
                Set.of(ApiScope.BOOKINGS_READ, ApiScope.BOOKINGS_WRITE, ApiScope.CANCELLATIONS_REQUEST));
        clerk = key(tenant, ApiKeyKind.SERVER, EnumSet.complementOf(EnumSet.of(ApiScope.CANCELLATIONS_APPROVE)));
        assertEquals(201, putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        assertEquals(201, putSlot(server, SLOT, refundableSlot()).getStatusCode().value());
    }

    @Test
    void agentRequestIsRefundedOnlyAfterTheMerchantApproves() throws Exception {
        String bookingId = confirmed(agent, "cust-1");

        ResponseEntity<Map> requested = request(agent, bookingId, TOTAL, "일정이 바뀌어 참석할 수 없음");

        assertEquals(202, requested.getStatusCode().value());
        assertEquals("CONFIRMED", requested.getBody().get("status"));
        Map<String, Object> cancellation = cancellation(requested);
        assertEquals("AWAITING_APPROVAL", cancellation.get("status"));
        assertEquals(krw(TOTAL), cancellation.get("refund"));
        assertEquals("일정이 바뀌어 참석할 수 없음", cancellation.get("reason"));
        assertEquals(Set.of("status", "refund", "reason", "requestedAt"), cancellation.keySet());
        assertEquals(requested.getBody().get("updatedAt"), cancellation.get("requestedAt"));
        assertNext(requested, "WAIT", "MERCHANT");
        assertEquals(300, requested.getBody().get("pollAfterSeconds"));
        assertNotRefunded(bookingId);

        // 다시 요청해도 새로 만들지 않는다. 금액이 틀려도 이미 받은 요청의 상태를 알려준다.
        assertEquals(requested.getBody(), request(agent, bookingId, 1, "다른 사유").getBody());
        // 승인할 수 있는 키가 요청 주소를 불러도 승인한 것으로 보지 않는다.
        assertEquals(cancellation, cancellation(request(server, bookingId, 1, null)));
        assertNotRefunded(bookingId);
        assertEquals(List.of(bookingId), listed(server, "AWAITING_APPROVAL"));
        assertEquals(List.of(bookingId), listed(agent, "AWAITING_APPROVAL"));
        assertEquals(List.of(), listed(server, "COMPLETED"));

        ResponseEntity<Map> approved = approve(server, bookingId);

        assertEquals(200, approved.getStatusCode().value());
        assertEquals("CANCELLED", approved.getBody().get("status"));
        assertEquals("COMPLETED", cancellation(approved).get("status"));
        assertEquals(krw(TOTAL), cancellation(approved).get("refund"));
        assertTrue(cancellation(approved).containsKey("completedAt"));
        assertNext(approved, "NONE", "NOBODY");
        assertFalse(approved.getBody().containsKey("pollAfterSeconds"));
        assertRefundedOnce(bookingId);
        // 고객이 적은 사유는 결제사로 보내지 않는다.
        assertEquals("예약 취소", CANCEL_REQUESTS.get(0).get("cancelReason"));
        assertEquals(List.of(bookingId), listed(server, "COMPLETED"));
        assertEquals(List.of(), listed(server, "AWAITING_APPROVAL"));
        assertEquals(List.of(bookingId), ids(get("/bookings?status=CANCELLED", agent).getBody()));

        // 끝난 뒤에 같은 요청이 다시 와도 결과만 돌려준다.
        assertEquals(approved.getBody(), approve(server, bookingId).getBody());
        ResponseEntity<Map> repeated = request(agent, bookingId, TOTAL, null);
        assertEquals(200, repeated.getStatusCode().value());
        assertEquals(cancellation(approved), cancellation(repeated));
        assertProblem(reject(server, bookingId, "늦은 거절"), 409, "INVALID_BOOKING_STATE");
        recovery.recoverPayment(paymentId(bookingId));
        assertRefundedOnce(bookingId);
        // 자리가 돌아왔으므로 같은 고객이 다시 예약할 수 있다.
        assertEquals(201, book(agent, booking("cust-1", 2)).getStatusCode().value());
    }

    @Test
    void merchantDecidesOnTheScreen() throws Exception {
        String approved = confirmed(agent, "cust-1");
        String rejected = confirmed(agent, "cust-2");
        request(agent, approved, TOTAL, "일정이 바뀌었습니다");
        request(agent, rejected, TOTAL, null);
        assertEquals(Map.of("awaitingApproval", 2), onScreen(HttpMethod.GET, "/cancellations/summary", null).getBody());

        Map<String, Object> waiting = onScreen(HttpMethod.GET, "?cancellationStatus=AWAITING_APPROVAL", null).getBody();
        assertEquals(List.of(rejected, approved), ids(waiting));
        Map<String, Object> shown = ((List<Map<String, Object>>) waiting.get("items")).get(1);
        assertEquals(Map.of("reference", "cust-1", "name", "김고객", "phone", "010-1234-5678"), shown.get("customer"));
        assertEquals("일정이 바뀌었습니다", ((Map<?, ?>) shown.get("cancellation")).get("reason"));

        ResponseEntity<Map> refunded = onScreen(HttpMethod.POST, "/" + approved + "/cancellation/approve", null);
        assertEquals("CANCELLED", refunded.getBody().get("status"));
        assertEquals("COMPLETED", cancellation(refunded).get("status"));
        assertEquals(refunded.getBody(), onScreen(HttpMethod.POST, "/" + approved + "/cancellation/approve", null).getBody());
        ResponseEntity<Map> refused = onScreen(HttpMethod.POST, "/" + rejected + "/cancellation/reject",
                Map.of("reason", "재료를 이미 준비했습니다"));
        assertEquals("REJECTED", cancellation(refused).get("status"));
        assertProblem(onScreen(HttpMethod.POST, "/" + rejected + "/cancellation/approve", null), 409, "INVALID_BOOKING_STATE");

        assertEquals("재료를 이미 준비했습니다",
                cancellation(get("/bookings/" + rejected, agent)).get("rejectionReason"));
        assertEquals("CANCELED", toss(approved).get("status"));
        assertEquals("DONE", toss(rejected).get("status"));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
        assertStock(SLOT, 10, 8, 0);
        assertEquals(Map.of("awaitingApproval", 0), onScreen(HttpMethod.GET, "/cancellations/summary", null).getBody());
        // 키가 아니라 사람이 결정했다고 남는다.
        assertEquals(2, count("""
                select count(*) from booking_cancellations
                where booking_id in (?, ?) and decided_by is null and decided_by_user = 'USER-merchant-1'
                """, approved, rejected));
        assertEquals(List.of("BOOKING_CANCELLATION_REJECTED"), jdbc.queryForList(
                "select action from security_audit_events where resource_id = ? and outcome = 'GRANTED'", String.class, rejected));
    }

    @Test
    void screenListsWhoBookedEachSlot() throws Exception {
        assertEquals(201, putSlot(server, "slot-other", slot("pottery")).getStatusCode().value());
        String paid = confirmed(agent, "cust-1");
        String held = id(book(agent, booking("cust-2", 1)));
        String elsewhere = id(book(server, Map.of("slotId", "slot-other", "quantity", 1,
                "customer", Map.of("reference", "cust-1"))));

        assertEquals(List.of(elsewhere, held, paid), ids(onScreen(HttpMethod.GET, "", null).getBody()));
        assertEquals(List.of(held, paid), ids(onScreen(HttpMethod.GET, "?slotId=" + SLOT, null).getBody()));
        Map<String, Object> confirmed = onScreen(HttpMethod.GET, "?status=CONFIRMED", null).getBody();
        assertEquals(List.of(paid), ids(confirmed));
        assertEquals("김고객", ((Map<?, ?>) ((List<Map<String, Object>>) confirmed.get("items")).get(0)
                .get("customer")).get("name"));
        assertEquals(List.of(), ids(onScreen(otherTenant, "ADMIN", HttpMethod.GET, "", null).getBody()));
    }

    @Test
    void screenIsOnlyForAdministratorsOfTheMerchant() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        request(agent, bookingId, TOTAL, null);
        String approve = "/" + bookingId + "/cancellation/approve";
        String reject = "/" + bookingId + "/cancellation/reject";
        String list = "?cancellationStatus=AWAITING_APPROVAL";

        for (String path : List.of(list, "/cancellations/summary")) {
            assertEquals(403, onScreen(tenant, "CUSTOMER", HttpMethod.GET, path, null).getStatusCode().value());
            assertEquals(401, rest.exchange("/api/admin/bookings" + path, HttpMethod.GET, json(server, null), String.class)
                    .getStatusCode().value());
        }
        assertEquals(403, onScreen(tenant, "CUSTOMER", HttpMethod.POST, approve, null).getStatusCode().value());
        assertEquals(403, onScreen(tenant, "SELLER", HttpMethod.POST, reject, Map.of("reason", "거절")).getStatusCode().value());
        assertEquals(List.of(), ids(onScreen(otherTenant, "ADMIN", HttpMethod.GET, list, null).getBody()));
        assertEquals(Map.of("awaitingApproval", 0),
                onScreen(otherTenant, "ADMIN", HttpMethod.GET, "/cancellations/summary", null).getBody());
        assertProblem(onScreen(otherTenant, "ADMIN", HttpMethod.POST, approve, null), 404, "BOOKING_NOT_FOUND");
        assertProblem(onScreen(otherTenant, "ADMIN", HttpMethod.POST, reject, Map.of("reason", "거절")), 404, "BOOKING_NOT_FOUND");

        assertInvalid(onScreen(HttpMethod.GET, "?cancellationStatus=DONE", null), "cancellationStatus");
        assertInvalid(onScreen(HttpMethod.GET, "?status=PAID", null), "status");
        assertInvalid(onScreen(HttpMethod.GET, "?slotId=no+spaces", null), "slotId");
        assertInvalid(onScreen(HttpMethod.GET, list + "&cursor=x", null), "cursor");
        assertInvalid(onScreen(HttpMethod.POST, reject, Map.of("reason", " ")), "reason");
        assertEquals("AWAITING_APPROVAL", cancellation(get("/bookings/" + bookingId, agent)).get("status"));
        assertNotRefunded(bookingId);
    }

    @Test
    void refundCannotStartWithoutExactlyOneDecider() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        request(agent, bookingId, TOTAL, null);
        String start = "update booking_cancellations set status = 'PROCESSING', decided_at = now(), ";

        for (String decider : List.of("decided_by = null", "decided_by = requested_by, decided_by_user = 'USER-1'")) {
            assertThrows(DataIntegrityViolationException.class,
                    () -> jdbc.update(start + decider + " where booking_id = ?", bookingId));
        }
        assertNotRefunded(bookingId);
    }

    @Test
    void agentKeyNeverStartsARefund() throws Exception {
        String bookingId = confirmed(agent, "cust-1");

        for (int round = 0; round < 2; round++) {
            assertEquals(403, approve(agent, bookingId).getStatusCode().value());
            together(4, i -> request(agent, bookingId, TOTAL, null)).forEach(response ->
                    assertEquals("AWAITING_APPROVAL", cancellation(response).get("status")));
            ResponseEntity<Map> refused = approve(agent, bookingId);
            assertProblem(refused, 403, "ACCESS_DENIED");
            assertEquals("cancellations:approve", refused.getBody().get("requiredScope"));
            assertProblem(reject(agent, bookingId, "거절"), 403, "ACCESS_DENIED");
            assertProblem(release(agent, bookingId), 409, "INVALID_BOOKING_STATE");
            assertProblem(checkout(agent, bookingId), 409, "INVALID_BOOKING_STATE");
            recovery.recoverPayment(paymentId(bookingId));
            assertFalse(cancellations.paymentsToRecover().contains(paymentId(bookingId)));
            assertNotRefunded(bookingId);
            // 거절된 뒤 다시 요청해도 다시 승인을 기다린다.
            assertEquals(200, reject(server, bookingId, "이미 준비를 시작했습니다").getStatusCode().value());
        }

        // 사업자가 승인했지만 결제사가 거절한 뒤에 에이전트가 다시 요청해도 이전 승인을 이어 쓰지 않는다.
        request(agent, bookingId, TOTAL, null);
        FAIL_CANCEL.set(true);
        assertEquals("FAILED", cancellation(approve(server, bookingId)).get("status"));
        FAIL_CANCEL.set(false);
        assertEquals("AWAITING_APPROVAL", cancellation(request(agent, bookingId, TOTAL, null)).get("status"));
        recovery.recoverPayment(paymentId(bookingId));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
        assertEquals("CONFIRMED", get("/bookings/" + bookingId, agent).getBody().get("status"));
        assertStock(SLOT, 10, 8, 0);
    }

    @Test
    void keyThatMayApproveRefundsAtOnceEvenAfterTheDeadline() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        closeWindow(bookingId);

        for (String key : List.of(agent, clerk)) {
            ResponseEntity<Map> late = request(key, bookingId, TOTAL, null);
            assertProblem(late, 409, "CANCELLATION_WINDOW_CLOSED");
            assertNext(late, "CONTACT_MERCHANT", "CUSTOMER");
        }
        assertEquals(0, count("select count(*) from booking_cancellations where booking_id = ?", bookingId));

        String approver = key(tenant, ApiKeyKind.SERVER, Set.of(ApiScope.CANCELLATIONS_APPROVE));
        ResponseEntity<Map> cancelled = request(approver, bookingId, TOTAL, null);

        assertEquals(200, cancelled.getStatusCode().value());
        assertEquals("CANCELLED", cancelled.getBody().get("status"));
        assertFalse(cancellation(cancelled).containsKey("reason"));
        assertRefundedOnce(bookingId);
    }

    @Test
    void requestMadeBeforeTheDeadlineCanBeApprovedAfterIt() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        assertEquals(202, request(clerk, bookingId, TOTAL, null).getStatusCode().value());
        closeWindow(bookingId);

        assertEquals("AWAITING_APPROVAL", cancellation(request(agent, bookingId, TOTAL, null)).get("status"));
        assertEquals("CANCELLED", approve(server, bookingId).getBody().get("status"));
        assertRefundedOnce(bookingId);
    }

    @Test
    void bookingWithoutARefundDeadlineIsNotCancelledByCustomers() throws Exception {
        assertEquals(201, putSlot(server, "slot-final", slot("pottery")).getStatusCode().value());
        String bookingId = confirmed(agent, Map.of("slotId", "slot-final", "quantity", 2,
                "customer", Map.of("reference", "cust-1")));

        assertProblem(request(agent, bookingId, TOTAL, null), 409, "CANCELLATION_WINDOW_CLOSED");
        assertEquals("CANCELLED", request(server, bookingId, TOTAL, null).getBody().get("status"));
    }

    @Test
    void rejectedBookingStaysValidAndCanBeRequestedAgain() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        assertProblem(approve(server, bookingId), 409, "INVALID_BOOKING_STATE");
        assertProblem(reject(server, bookingId, "거절"), 409, "INVALID_BOOKING_STATE");
        request(agent, bookingId, TOTAL, null);

        ResponseEntity<Map> rejected = reject(server, bookingId, "재료를 이미 준비했습니다");

        assertEquals(200, rejected.getStatusCode().value());
        assertEquals("CONFIRMED", rejected.getBody().get("status"));
        assertEquals("REJECTED", cancellation(rejected).get("status"));
        assertEquals("재료를 이미 준비했습니다", cancellation(rejected).get("rejectionReason"));
        assertNext(rejected, "CONTACT_MERCHANT", "CUSTOMER");
        assertFalse(rejected.getBody().containsKey("pollAfterSeconds"));
        assertEquals(rejected.getBody(), reject(server, bookingId, "다른 사유").getBody());
        assertProblem(approve(server, bookingId), 409, "INVALID_BOOKING_STATE");
        assertNotRefunded(bookingId);

        assertEquals("AWAITING_APPROVAL", cancellation(request(agent, bookingId, TOTAL, null)).get("status"));
        assertEquals(List.of(), listed(server, "REJECTED"));
        assertEquals("CANCELLED", approve(server, bookingId).getBody().get("status"));
        assertRefundedOnce(bookingId);
        // 누가 요청하고 결정했는지는 요청마다 남는다.
        assertEquals(List.of("REJECTED", "COMPLETED"), jdbc.queryForList(
                "select status from booking_cancellations where booking_id = ? order by requested_at", String.class, bookingId));
        assertEquals(0, count("""
                select count(*) from booking_cancellations c join api_keys r on r.api_key_id = c.requested_by
                join api_keys d on d.api_key_id = c.decided_by
                where c.booking_id = ? and not (r.kind = 'AGENT' and d.kind = 'SERVER')
                """, bookingId));
    }

    @Test
    void refundMustMatchWhatTheCustomerWasTold() throws Exception {
        String bookingId = confirmed(agent, "cust-1");

        ResponseEntity<Map> different = request(agent, bookingId, TOTAL - 1, null);

        assertProblem(different, 409, "REFUND_AMOUNT_CHANGED");
        assertEquals(krw(TOTAL), different.getBody().get("actualRefund"));

        // 사업자가 토스 화면에서 일부를 먼저 환불했다.
        refundOnTossConsole(bookingId, 20000);
        recovery.recoverPayment(paymentId(bookingId));
        observe(bookingId);
        assertEquals("CONFIRMED", get("/bookings/" + bookingId, agent).getBody().get("status"));
        assertEquals(krw(50000), request(server, bookingId, TOTAL, null).getBody().get("actualRefund"));

        ResponseEntity<Map> rest = request(server, bookingId, 50000, null);

        assertEquals("CANCELLED", rest.getBody().get("status"));
        assertEquals(krw(50000), cancellation(rest).get("refund"));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
        assertEquals("CANCELED", toss(bookingId).get("status"));
    }

    @Test
    void lostRefundResponseIsSettledByRecoveryWithoutRefundingTwice() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        request(agent, bookingId, TOTAL, null);
        DROP_CANCEL_RESPONSE.set(true);

        ResponseEntity<Map> approved = approve(server, bookingId);

        assertEquals(202, approved.getStatusCode().value());
        assertEquals("CONFIRMED", approved.getBody().get("status"));
        assertEquals("PROCESSING", cancellation(approved).get("status"));
        assertNext(approved, "WAIT", "SYSTEM");
        assertEquals(15, approved.getBody().get("pollAfterSeconds"));
        assertEquals(202, approve(server, bookingId).getStatusCode().value());
        assertProblem(reject(server, bookingId, "늦은 거절"), 409, "INVALID_BOOKING_STATE");
        assertTrue(cancellations.paymentsToRecover().contains(paymentId(bookingId)));

        together(3, i -> {
            recovery.recoverPayment(paymentId(bookingId));
            return null;
        });

        assertEquals("CANCELLED", get("/bookings/" + bookingId, agent).getBody().get("status"));
        assertRefundedOnce(bookingId);
        assertFalse(cancellations.paymentsToRecover().contains(paymentId(bookingId)));
    }

    @Test
    void approvedRefundSurvivesATossOutage() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        FAIL_LOOKUPS.set(2);

        assertEquals("PROCESSING", cancellation(request(server, bookingId, TOTAL, null)).get("status"));
        recovery.recoverPayment(paymentId(bookingId));
        assertNotRefunded(bookingId);
        assertEquals("PROCESSING", cancellation(get("/bookings/" + bookingId, agent)).get("status"));

        together(3, i -> {
            recovery.recoverPayment(paymentId(bookingId));
            return null;
        });

        assertEquals("CANCELLED", get("/bookings/" + bookingId, agent).getBody().get("status"));
        assertRefundedOnce(bookingId);
    }

    @Test
    void serverStoppedBeforeOrAfterTheRefundIsResumed() throws Exception {
        String before = confirmed(agent, "cust-1");
        String after = confirmed(agent, "cust-2");
        doThrow(new TransientDataAccessResourceException("Injected stop before the refund")).doCallRealMethod()
                .when(refunds).refund(any(), any(), any());
        assertEquals("PROCESSING", cancellation(request(server, before, TOTAL, null)).get("status"));
        assertNotRefunded(before);
        doThrow(new TransientDataAccessResourceException("Injected stop after the refund")).doCallRealMethod()
                .when(restoration).restoreConfirmedReservation(any(), any());
        ResponseEntity<Map> refunded = request(server, after, TOTAL, null);
        assertEquals("PROCESSING", cancellation(refunded).get("status"));
        assertEquals("CONFIRMED", refunded.getBody().get("status"));
        assertStock(SLOT, 10, 6, 0);

        recovery.reconcile();

        for (String bookingId : List.of(before, after)) {
            assertEquals("CANCELLED", get("/bookings/" + bookingId, agent).getBody().get("status"));
            assertEquals("CANCELED", toss(bookingId).get("status"));
        }
        assertEquals(2, TOSS_CANCEL_CALLS.get());
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void refusedRefundKeepsTheBookingAndCanBeTriedAgain() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        request(agent, bookingId, TOTAL, null);
        FAIL_CANCEL.set(true);

        ResponseEntity<Map> failed = approve(server, bookingId);

        assertEquals(200, failed.getStatusCode().value());
        assertEquals("CONFIRMED", failed.getBody().get("status"));
        assertEquals("FAILED", cancellation(failed).get("status"));
        assertNext(failed, "CONTACT_MERCHANT", "CUSTOMER");
        assertEquals(failed.getBody(), approve(server, bookingId).getBody());
        assertStock(SLOT, 10, 8, 0);
        FAIL_CANCEL.set(false);
        recovery.recoverPayment(paymentId(bookingId));
        assertEquals(1, TOSS_CANCEL_CALLS.get());

        assertEquals("CANCELLED", request(server, bookingId, TOTAL, null).getBody().get("status"));
        assertEquals(2, TOSS_CANCEL_CALLS.get());
        // 토스는 같은 멱등키에 이전 거절을 되돌려주므로 새 요청은 새 키로 보낸다.
        assertNotEquals(CANCEL_REQUESTS.get(0).get("idempotencyKey"), CANCEL_REQUESTS.get(1).get("idempotencyKey"));
        // 새 환불이 성공해도 거절된 환불의 기록은 바뀌지 않는다.
        recovery.recoverPayment(paymentId(bookingId));
        recovery.reconcile();
        assertEquals(List.of("FAILED", "SUCCEEDED"), jdbc.queryForList(
                "select status from refunds where payment_id = ? order by created_at", String.class, paymentId(bookingId)));
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void concurrentDecisionsRefundAtMostOnce() throws Exception {
        String approvedTwice = confirmed(agent, "cust-1");
        request(agent, approvedTwice, TOTAL, null);
        together(4, i -> i < 3 ? approve(server, approvedTwice) : request(server, approvedTwice, TOTAL, null))
                .forEach(response -> assertTrue(response.getStatusCode().is2xxSuccessful(),
                        () -> String.valueOf(response.getBody())));
        assertEquals("CANCELLED", get("/bookings/" + approvedTwice, agent).getBody().get("status"));
        assertRefundedOnce(approvedTwice);

        String contested = confirmed(agent, "cust-2");
        request(agent, contested, TOTAL, null);
        var decisions = together(2, i -> i == 0 ? approve(server, contested) : reject(server, contested, "거절"));
        boolean approved = decisions.get(0).getStatusCode().is2xxSuccessful();
        assertProblem(decisions.get(approved ? 1 : 0), 409, "INVALID_BOOKING_STATE");
        assertEquals(approved ? "CANCELED" : "DONE", toss(contested).get("status"));
        assertEquals(approved ? "CANCELLED" : "CONFIRMED", get("/bookings/" + contested, agent).getBody().get("status"));

        String direct = confirmed(agent, "cust-3");
        int before = TOSS_CANCEL_CALLS.get();
        together(4, i -> request(server, direct, TOTAL, null));
        assertEquals("CANCELLED", get("/bookings/" + direct, agent).getBody().get("status"));
        assertEquals(before + 1, TOSS_CANCEL_CALLS.get());
        assertEquals(1, count("select count(*) from booking_cancellations where booking_id = ?", direct));
    }

    @Test
    void refundMadeOutsideTheApiAlsoCancelsTheBooking() throws Exception {
        String unasked = confirmed(agent, "cust-1");
        String waiting = confirmed(agent, "cust-2");
        String rejected = confirmed(agent, "cust-3");
        String refused = confirmed(agent, "cust-6");
        request(agent, waiting, TOTAL, "급한 일");
        request(agent, rejected, TOTAL, null);
        reject(server, rejected, "거절");
        FAIL_CANCEL.set(true);
        assertEquals("FAILED", cancellation(request(server, refused, TOTAL, null)).get("status"));
        FAIL_CANCEL.set(false);

        for (String bookingId : List.of(unasked, waiting, rejected, refused)) {
            refundOnTossConsole(bookingId, TOTAL);
            observe(bookingId);
            assertTrue(cancellations.paymentsToRecover().contains(paymentId(bookingId)));
            recovery.recoverPayment(paymentId(bookingId));

            ResponseEntity<Map> cancelled = get("/bookings/" + bookingId, agent);
            assertEquals("CANCELLED", cancelled.getBody().get("status"));
            assertEquals("COMPLETED", cancellation(cancelled).get("status"));
            assertEquals(krw(TOTAL), cancellation(cancelled).get("refund"));
            assertFalse(cancellations.paymentsToRecover().contains(paymentId(bookingId)));
        }
        assertEquals("급한 일", cancellation(get("/bookings/" + waiting, agent)).get("reason"));
        // 끝난 요청은 고쳐 쓰지 않는다.
        assertEquals(1, count("select count(*) from booking_cancellations where booking_id = ? and status = 'REJECTED'", rejected));
        assertEquals(1, count("select count(*) from booking_cancellations where booking_id = ? and status = 'FAILED'", refused));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
        assertStock(SLOT, 10, 10, 0);

        // 토스의 웹훅이 오면 복구 작업을 기다리지 않고 바로 반영한다.
        String notified = confirmed(agent, "cust-5");
        refundOnTossConsole(notified, TOTAL);
        rest.postForEntity("/api/payments/toss/webhooks/" + WEBHOOK_TOKEN, json(null, Map.of(
                "eventType", "PAYMENT_STATUS_CHANGED", "data", Map.of("paymentKey", "pay_test_" + notified,
                        "orderId", toss(notified).get("orderId"), "status", "CANCELED"))), Map.class);
        webhooks.processPendingEvents();
        assertEquals("CANCELLED", get("/bookings/" + notified, agent).getBody().get("status"));

        // 예약에 반영되기 전에 취소를 요청해도 다시 환불하지 않는다.
        String unsynced = confirmed(agent, "cust-4");
        refundOnTossConsole(unsynced, TOTAL);
        observe(unsynced);
        assertEquals("CANCELLED", request(agent, unsynced, TOTAL, null).getBody().get("status"));

        // 일부를 먼저 환불했으면 요청할 때 안내한 남은 금액이 그대로 남는다.
        String partly = confirmed(agent, "cust-7");
        refundOnTossConsole(partly, 20000);
        observe(partly);
        request(agent, partly, 50000, null);
        refundOnTossConsole(partly, 50000);
        observe(partly);
        recovery.recoverPayment(paymentId(partly));
        assertEquals(krw(50000), cancellation(get("/bookings/" + partly, agent)).get("refund"));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
    }

    @Test
    void reversedPaymentAlsoEndsAWaitingCancellation() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        request(agent, bookingId, TOTAL, null);

        transactions.executeWithoutResult(status -> bookingPayments.fail(bookingId));

        ResponseEntity<Map> reversed = get("/bookings/" + bookingId, agent);
        assertEquals("PAYMENT_FAILED", reversed.getBody().get("status"));
        assertEquals("COMPLETED", cancellation(reversed).get("status"));
        assertProblem(reject(server, bookingId, "거절"), 409, "INVALID_BOOKING_STATE");
        assertEquals("PAYMENT_FAILED", approve(server, bookingId).getBody().get("status"));
    }

    @Test
    void freeBookingIsCancelledWithoutAPayment() {
        assertEquals(201, putSlot(server, "slot-free", with(refundableSlot(), "unitPrice", krw(0))).getStatusCode().value());
        String bookingId = id(book(agent, Map.of("slotId", "slot-free", "quantity", 2,
                "customer", Map.of("reference", "cust-1"))));
        enterContact(page(checkout(agent, bookingId)));

        assertEquals(krw(0), request(agent, bookingId, 1000, null).getBody().get("actualRefund"));
        assertEquals(202, request(agent, bookingId, 0, null).getStatusCode().value());
        assertStock("slot-free", 10, 8, 0);
        ResponseEntity<Map> cancelled = approve(server, bookingId);

        assertEquals(200, cancelled.getStatusCode().value());
        assertEquals("CANCELLED", cancelled.getBody().get("status"));
        assertEquals(krw(0), cancellation(cancelled).get("refund"));
        assertEquals(cancelled.getBody(), approve(server, bookingId).getBody());
        assertStock("slot-free", 10, 10, 0);
        assertEquals(0, TOSS_CANCEL_CALLS.get());
    }

    @Test
    void onlyConfirmedBookingsAreCancelled() {
        String bookingId = id(book(agent, booking("cust-1", 2)));
        assertProblem(request(server, bookingId, TOTAL, null), 409, "INVALID_BOOKING_STATE");
        String page = page(checkout(agent, bookingId));
        assertProblem(request(server, bookingId, TOTAL, null), 409, "INVALID_BOOKING_STATE");
        enterContact(page);
        ResponseEntity<Map> unpaid = request(agent, bookingId, TOTAL, null);
        assertProblem(unpaid, 409, "INVALID_BOOKING_STATE");
        assertEquals("AWAITING_PAYMENT", unpaid.getBody().get("bookingStatus"));
        jdbc.update("update bookings set created_at = now() - interval '1 hour', expires_at = now() - interval '1 second' where booking_id = ?", bookingId);
        assertEquals("EXPIRED", request(agent, bookingId, TOTAL, null).getBody().get("bookingStatus"));
        release(agent, bookingId);
        assertProblem(request(server, bookingId, TOTAL, null), 409, "INVALID_BOOKING_STATE");
        assertEquals(0, count("select count(*) from booking_cancellations where booking_id = ?", bookingId));
    }

    @Test
    void otherKeysCannotSeeTheBooking() throws Exception {
        String bookingId = confirmed(agent, "cust-1");
        String otherAgent = key(tenant, ApiKeyKind.AGENT, Set.of(ApiScope.CANCELLATIONS_REQUEST));

        assertProblem(request(otherAgent, bookingId, TOTAL, null), 404, "BOOKING_NOT_FOUND");
        assertProblem(request(otherServer, bookingId, TOTAL, null), 404, "BOOKING_NOT_FOUND");
        request(agent, bookingId, TOTAL, null);
        assertProblem(approve(otherServer, bookingId), 404, "BOOKING_NOT_FOUND");
        assertProblem(reject(otherServer, bookingId, "거절"), 404, "BOOKING_NOT_FOUND");
        assertProblem(approve(clerk, bookingId), 403, "ACCESS_DENIED");
        assertEquals("cancellations:request",
                request(agentKey(), bookingId, TOTAL, null).getBody().get("requiredScope"));
        assertNotRefunded(bookingId);
    }

    @Test
    void invalidInputIsRefusedByField() {
        String path = "/bookings/bkg_00000000000000000000000000/cancellation";
        assertInvalid(call(HttpMethod.POST, path, agent, Map.of()), "expectedRefund");
        assertInvalid(call(HttpMethod.POST, path, agent, Map.of("expectedRefund", Map.of("amount", -1, "currency", "KRW"))),
                "expectedRefund.amount");
        assertInvalid(call(HttpMethod.POST, path, agent, Map.of("expectedRefund", Map.of("amount", 1, "currency", "USD"))),
                "expectedRefund.currency");
        assertInvalid(call(HttpMethod.POST, path, agent, body(TOTAL, " ")), "reason");
        assertInvalid(call(HttpMethod.POST, path, agent, body(TOTAL, "가".repeat(201))), "reason");
        assertInvalid(call(HttpMethod.POST, path, agent, Map.of("expectedRefund", krw(TOTAL), "approve", true)), "approve");
        assertProblem(call(HttpMethod.POST, path, agent, null), 400, "MALFORMED_REQUEST_BODY");
        assertInvalid(call(HttpMethod.POST, path + "/reject", server, Map.of()), "reason");
        assertInvalid(call(HttpMethod.POST, path + "/reject", server, Map.of("reason", "")), "reason");
        assertInvalid(get("/bookings?cancellationStatus=DONE", agent), "cancellationStatus");
        assertProblem(call(HttpMethod.POST, path, agent, body(TOTAL, "가".repeat(200))), 404, "BOOKING_NOT_FOUND");
    }

    @Test
    void listCombinesTheCancellationFilterWithPagesAndOwnership() throws Exception {
        String otherAgent = key(tenant, ApiKeyKind.AGENT, EnumSet.of(ApiScope.BOOKINGS_READ, ApiScope.BOOKINGS_WRITE,
                ApiScope.CANCELLATIONS_REQUEST));
        List<String> waiting = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String key = i == 1 ? otherAgent : agent;
            String bookingId = confirmed(key, "cust-" + i);
            request(key, bookingId, TOTAL, null);
            waiting.add(0, bookingId);
        }
        id(book(agent, booking("cust-9", 1)));

        assertEquals(waiting, listed(server, "AWAITING_APPROVAL"));
        assertEquals(List.of(waiting.get(1)), listed(otherAgent, "AWAITING_APPROVAL"));
        Map<String, Object> first = get("/bookings?cancellationStatus=AWAITING_APPROVAL&limit=2", server).getBody();
        assertEquals(waiting.subList(0, 2), ids(first));
        Map<String, Object> second = get("/bookings?cancellationStatus=AWAITING_APPROVAL&limit=2&cursor="
                + first.get("nextCursor"), server).getBody();
        assertEquals(waiting.subList(2, 3), ids(second));
        assertFalse(second.containsKey("nextCursor"));
        assertEquals(List.of(), ids(get("/bookings?cancellationStatus=AWAITING_APPROVAL&status=HELD", server).getBody()));
    }

    /** 결제까지 마친 2명 예약 */
    private String confirmed(String key, String customerReference) throws Exception {
        return confirmed(key, booking(customerReference, 2));
    }

    private String confirmed(String key, Map<String, Object> booking) throws Exception {
        String bookingId = id(book(key, booking));
        String page = page(checkout(key, bookingId));
        String orderId = (String) ((Map<?, ?>) enterContact(page).getBody().get("payment")).get("orderId");
        onPage(HttpMethod.POST, page + "/confirm",
                Map.of("paymentKey", "pay_test_" + bookingId, "orderId", orderId, "amount", TOTAL));
        awaitPaymentEnd(key, bookingId, "CONFIRMED");
        return bookingId;
    }

    private ResponseEntity<Map> request(String key, String bookingId, long expectedRefund, String reason) {
        return call(HttpMethod.POST, "/bookings/" + bookingId + "/cancellation", key, body(expectedRefund, reason));
    }

    private ResponseEntity<Map> approve(String key, String bookingId) {
        return call(HttpMethod.POST, "/bookings/" + bookingId + "/cancellation/approve", key, null);
    }

    private ResponseEntity<Map> reject(String key, String bookingId, String reason) {
        return call(HttpMethod.POST, "/bookings/" + bookingId + "/cancellation/reject", key, Map.of("reason", reason));
    }

    /** 고객사의 관리자가 예약 관리 화면에서 보낸 요청 */
    private ResponseEntity<Map> onScreen(HttpMethod method, String path, Object body) {
        return onScreen(tenant, "ADMIN", method, path, body);
    }

    private ResponseEntity<Map> onScreen(String tenantId, String role, HttpMethod method, String path, Object body) {
        HttpHeaders headers = signedInHeaders(tenantId, role);
        headers.set("X-EverySale-User-Id", "USER-merchant-1");
        return rest.exchange("/api/admin/bookings" + path, method, new HttpEntity<>(body, headers), Map.class);
    }

    private Map<String, Object> body(long expectedRefund, String reason) {
        Map<String, Object> body = new HashMap<>(Map.of("expectedRefund", krw(expectedRefund)));
        if (reason != null) {
            body.put("reason", reason);
        }
        return body;
    }

    private Map<String, Object> krw(long amount) {
        return Map.of("amount", (int) amount, "currency", "KRW");
    }

    private Map<String, Object> refundableSlot() {
        return with(slot("pottery"), "refundableUntil", format(OffsetDateTime.now(SEOUL).plusDays(4)));
    }

    private void closeWindow(String bookingId) {
        jdbc.update("update bookings set refundable_until = now() - interval '1 second' where booking_id = ?", bookingId);
    }

    private Map<String, Object> cancellation(ResponseEntity<Map> response) {
        assertTrue(response.getBody().containsKey("cancellation"), () -> String.valueOf(response.getBody()));
        return (Map<String, Object>) response.getBody().get("cancellation");
    }

    private void assertNext(ResponseEntity<Map> response, String type, String actor) {
        Map<?, ?> next = (Map<?, ?>) response.getBody().get("nextAction");
        assertEquals(List.of(type, actor), List.of(next.get("type"), next.get("actor")));
    }

    private List<String> listed(String key, String cancellationStatus) {
        return ids(get("/bookings?cancellationStatus=" + cancellationStatus, key).getBody());
    }

    private List<String> ids(Map<String, Object> page) {
        return ((List<Map<String, Object>>) page.get("items")).stream()
                .map(booking -> (String) booking.get("bookingId")).toList();
    }

    private void assertNotRefunded(String bookingId) {
        assertEquals("DONE", toss(bookingId).get("status"));
        assertEquals(0, TOSS_CANCEL_CALLS.get());
        assertEquals(0, count("select count(*) from refunds where payment_id = ?", paymentId(bookingId)));
        assertEquals("CONFIRMED", jdbc.queryForObject("select status from bookings where booking_id = ?",
                String.class, bookingId));
    }

    /** 이 예약의 결제가 토스에서 한 번만 취소됐고 우리 기록과 재고도 한 번만 되돌아갔다. */
    private void assertRefundedOnce(String bookingId) {
        assertEquals("CANCELED", toss(bookingId).get("status"));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
        assertEquals(List.of("SUCCEEDED"), jdbc.queryForList(
                "select status from refunds where payment_id = ? and source_type = 'CANCELLATION'", String.class,
                paymentId(bookingId)));
        assertEquals("REFUNDED", jdbc.queryForObject("select status from payments where reservation_id = ?",
                String.class, bookingId));
        assertEquals("REFUNDED", jdbc.queryForObject("select status from orders where reservation_id = ?",
                String.class, bookingId));
        assertEquals("RELEASED", jdbc.queryForObject("select status from inventory_reservations where reservation_id = ?",
                String.class, bookingId));
        assertStock(SLOT, 10, 10, 0);
    }

    private String paymentId(String bookingId) {
        return jdbc.queryForObject("select payment_id from payments where reservation_id = ?", String.class, bookingId);
    }

    private Map<String, Object> toss(String bookingId) {
        return TOSS_PAYMENTS.get("pay_test_" + bookingId);
    }

    /** 토스의 결제 상태를 결제 기록에만 반영한다. 예약에는 아직 반영하지 않는다. */
    private void observe(String bookingId) {
        refundLedger.observe(paymentId(bookingId), toss.getPaymentStatus("pay_test_" + bookingId), null, false);
    }

    /** 사업자가 우리를 거치지 않고 토스 화면에서 환불한다. */
    private void refundOnTossConsole(String bookingId, long amount) {
        Map<String, Object> payment = toss(bookingId);
        synchronized (payment) {
            BigDecimal balance = new BigDecimal(payment.get("balanceAmount").toString()).subtract(BigDecimal.valueOf(amount));
            List<Object> cancels = (List<Object>) payment.get("cancels");
            cancels.add(Map.of("transactionKey", "console-" + bookingId + "-" + cancels.size(),
                    "cancelAmount", BigDecimal.valueOf(amount), "cancelStatus", "DONE"));
            payment.put("balanceAmount", balance);
            payment.put("status", balance.signum() == 0 ? "CANCELED" : "PARTIAL_CANCELED");
        }
    }
}
