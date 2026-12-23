package com.example.payment;

import com.example.payment.application.service.TossIntentStateWriter;
import com.example.payment.application.service.TossPaymentIntentService;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.infrastructure.messaging.outbox.OutboxEventService;
import com.example.payment.infrastructure.tenancy.TenantContext;
import com.example.payment.presentation.dto.request.TossPaymentConfirmRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.example.payment.FullCommerceTestcontainersSupport.DROP_CONFIRM_RESPONSE;
import static com.example.payment.FullCommerceTestcontainersSupport.FAIL_LOOKUPS;
import static com.example.payment.FullCommerceTestcontainersSupport.ON_CONFIRM;
import static com.example.payment.FullCommerceTestcontainersSupport.REJECT_NEXT_CONFIRM;
import static com.example.payment.FullCommerceTestcontainersSupport.TOSS_CANCEL_CALLS;
import static com.example.payment.FullCommerceTestcontainersSupport.TOSS_CONFIRM_CALLS;
import static com.example.payment.FullCommerceTestcontainersSupport.TOSS_PAYMENTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * v1 3단계: 승인 응답이 끊겨도 이중 결제 없이 CONFIRMED 또는 PAYMENT_FAILED로 끝나야 한다.
 * 토스만 가짜 서버이고 승인, 확정, 환불은 실제 워크플로가 처리한다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.recovery.fixed-delay-ms=86400000",
        // 다른 테스트의 워커가 이 테스트의 워크플로를 가져가면 주입한 장애를 지나친다.
        "app.temporal.task-queue=api-v1-checkout-payment"
})
class ApiV1CheckoutPaymentIntegrationTest extends ApiV1IntegrationTestSupport {

    private static final long TOTAL = 70000;

    @DynamicPropertySource
    static void commerce(DynamicPropertyRegistry registry) {
        FullCommerceTestcontainersSupport.registerCommerceProperties(registry);
    }

    @AfterAll
    static void stopToss() {
        FullCommerceTestcontainersSupport.stopTossStub();
    }

    @Autowired private BookingService bookings;
    @Autowired private TossPaymentIntentService payments;
    @Autowired private TossIntentStateWriter paymentIntents;
    @MockitoSpyBean private OutboxEventService outbox;

    private final AtomicBoolean orderCannotBePaid = new AtomicBoolean();
    private String agent;
    private String bookingId;
    private String page;
    private String orderId;

    @BeforeEach
    void openPaymentPage() {
        FullCommerceTestcontainersSupport.resetTossStub();
        doAnswer(call -> {
            if (orderCannotBePaid.get() && "ORDER_PAID".equals(call.getArgument(2))) {
                throw new TransientDataAccessResourceException("Injected order completion failure");
            }
            return call.callRealMethod();
        }).when(outbox).record(any(), any(), any(), any(), any(), any());

        agent = agentKey();
        assertEquals(201, putOffering(server, "pottery", "도자기 클래스").getStatusCode().value());
        assertEquals(201, putSlot(server, SLOT, slot("pottery")).getStatusCode().value());
        bookingId = id(book(agent, booking("cust-1", 2)));
        page = page(checkout(agent, bookingId));
        orderId = (String) ((Map<?, ?>) enterContact(page).getBody().get("payment")).get("orderId");
    }

    @Test
    void approvedPaymentConfirmsTheBookingOnce() throws Exception {
        assertEquals(200, pay("key-1").getStatusCode().value());

        Map<String, Object> confirmed = awaitEnd("CONFIRMED");
        assertFalse(confirmed.containsKey("checkout"));
        assertFalse(confirmed.containsKey("expiresAt"));
        assertFalse(confirmed.containsKey("pollAfterSeconds"));
        assertEquals("NONE", ((Map<?, ?>) confirmed.get("nextAction")).get("type"));
        assertPaidOnce();

        // 새로고침이나 늦게 도착한 같은 요청은 결과만 돌려받는다.
        assertEquals("CONFIRMED", pay("key-1").getBody().get("status"));
        assertProblem(release(agent, bookingId), 409, "INVALID_BOOKING_STATE");
        assertProblem(checkout(agent, bookingId), 409, "INVALID_BOOKING_STATE");
        assertPaidOnce();
    }

    @Test
    void lostApprovalResponseStillEndsInOnePayment() throws Exception {
        DROP_CONFIRM_RESPONSE.set(true);
        // 토스의 결제 조회도 처음에는 되지 않는다.
        FAIL_LOOKUPS.set(1);

        // 결과를 모르는 고객의 브라우저가 같은 요청을 겹쳐 보낸다.
        together(4, i -> pay("key-1")).forEach(response ->
                assertEquals(200, response.getStatusCode().value(), () -> String.valueOf(response.getBody())));

        Map<String, Object> waiting = get("/bookings/" + bookingId, agent).getBody();
        assertEquals("PAYMENT_PROCESSING", waiting.get("status"));
        assertEquals("WAIT", ((Map<?, ?>) waiting.get("nextAction")).get("type"));
        assertEquals(15, waiting.get("pollAfterSeconds"));
        assertFalse(waiting.containsKey("expiresAt"));
        assertProblem(release(agent, bookingId), 409, "INVALID_BOOKING_STATE");

        awaitEnd("CONFIRMED");
        assertPaidOnce();
    }

    @Test
    void approvalThatCannotBeRecordedIsRefunded() throws Exception {
        orderCannotBePaid.set(true);

        pay("key-1");

        Map<String, Object> failed = awaitEnd("PAYMENT_FAILED");
        assertEquals("START_OVER", ((Map<?, ?>) failed.get("nextAction")).get("type"));
        assertEquals(1, TOSS_PAYMENTS.size());
        assertEquals("CANCELED", FullCommerceTestcontainersSupport.tossPayment(orderId).get("status"));
        assertEquals(1, TOSS_CANCEL_CALLS.get());
        assertStock(SLOT, 10, 10, 0);
        // 자리가 돌아왔으므로 같은 고객이 다시 예약할 수 있다.
        assertEquals(201, book(agent, booking("cust-1", 2)).getStatusCode().value());
    }

    @Test
    void rejectedCardReturnsTheSeatsWithoutRefund() throws Exception {
        REJECT_NEXT_CONFIRM.set("REJECT_CARD_COMPANY");

        pay("key-1");

        awaitEnd("PAYMENT_FAILED");
        assertEquals("PAYMENT_FAILED", onPage(HttpMethod.GET, page + "/booking", null).getBody().get("status"));
        assertTrue(TOSS_PAYMENTS.isEmpty());
        assertEquals(0, TOSS_CANCEL_CALLS.get());
        assertStock(SLOT, 10, 10, 0);
    }

    @Test
    void twoPaymentWindowsCannotBothBeApproved() throws Exception {
        together(4, i -> pay("key-" + i)).forEach(response ->
                assertEquals(200, response.getStatusCode().value(), () -> String.valueOf(response.getBody())));

        awaitEnd("CONFIRMED");
        assertPaidOnce();
    }

    @Test
    void releaseAndPaymentNeverBothHappen() throws Exception {
        var responses = together(2, i -> i == 0 ? pay("key-1") : release(agent, bookingId));

        if (responses.get(1).getStatusCode().is2xxSuccessful()) {
            assertEquals("RELEASED", get("/bookings/" + bookingId, agent).getBody().get("status"));
            assertTrue(TOSS_PAYMENTS.isEmpty());
            assertStock(SLOT, 10, 10, 0);
        } else {
            assertProblem(responses.get(1), 409, "INVALID_BOOKING_STATE");
            awaitEnd("CONFIRMED");
            assertPaidOnce();
        }
    }

    @Test
    void deadlineDuringApprovalDoesNotTakeTheSeatsBack() throws Exception {
        ON_CONFIRM.set(order -> {
            lapse(bookingId);
            bookings.expireLapsed();
        });

        pay("key-1");

        awaitEnd("CONFIRMED");
        assertPaidOnce();
    }

    @Test
    void paymentInterruptedBeforeApprovalIsFinishedByRecovery() throws Exception {
        // 결제를 시작한다고 저장한 직후 서버가 멈췄다. 고객의 브라우저도 응답을 받지 못했다.
        paymentIntents.authenticate(TossPaymentConfirmRequest.builder().intentId(intentId())
                .paymentKey(paymentKey("key-1")).orderId(orderId).amount(BigDecimal.valueOf(TOTAL)).build());
        assertEquals("PAYMENT_PROCESSING", pay("key-1").getBody().get("status"));
        assertEquals(0, TOSS_CONFIRM_CALLS.get());

        // 서버마다 복구 작업이 돌고 웹훅도 겹친다. 경로마다 테넌트 정보가 달라도 같은 결제로 이어져야 한다.
        together(3, i -> {
            if (i > 0) TenantContext.set("worker-" + i, null, null);
            try {
                return i == 2 ? payments.recoverIntentByProviderReference(paymentKey("key-1"), orderId)
                        : payments.reconcileRecoverableIntents(LocalDateTime.now().plusMinutes(1));
            } finally {
                TenantContext.clear();
            }
        });

        awaitEnd("CONFIRMED");
        assertPaidOnce();
    }

    private ResponseEntity<Map> pay(String key) {
        return onPage(HttpMethod.POST, page + "/confirm",
                Map.of("paymentKey", paymentKey(key), "orderId", orderId, "amount", TOTAL));
    }

    private String paymentKey(String key) {
        return "pay_test_" + runId + "_" + key;
    }

    private String intentId() {
        return jdbc.queryForObject("select payment_intent_id from bookings where booking_id = ?", String.class, bookingId);
    }

    /** 토스에는 승인된 결제가 하나이고 환불이 없으며, 우리 기록과 재고도 한 번만 팔린 것으로 남아야 한다. */
    private void assertPaidOnce() {
        assertEquals(1, TOSS_PAYMENTS.size());
        assertEquals("DONE", FullCommerceTestcontainersSupport.tossPayment(orderId).get("status"));
        assertEquals(1, TOSS_CONFIRM_CALLS.get());
        assertEquals(0, TOSS_CANCEL_CALLS.get());
        assertEquals(1, count("select count(distinct workflow_id) from payment_idempotencies where idempotency_key = ?",
                "booking:" + bookingId));
        assertEquals(1, count("select count(*) from payments where reservation_id = ?", bookingId));
        assertEquals(1, count("select count(*) from orders where reservation_id = ? and status = 'PAID'", bookingId));
        assertStock(SLOT, 10, 8, 0);
    }

    private Map<String, Object> awaitEnd(String expected) throws InterruptedException {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (true) {
            Map<String, Object> booking = get("/bookings/" + bookingId, agent).getBody();
            if (!"PAYMENT_PROCESSING".equals(booking.get("status")) || System.nanoTime() > deadline) {
                assertEquals(expected, booking.get("status"));
                return booking;
            }
            Thread.sleep(200);
        }
    }
}
