package com.example.payment;

import com.example.payment.application.service.TossWebhookService;
import com.example.payment.application.service.VirtualAccountDepositService;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import com.example.payment.presentation.dto.response.TossPaymentIntentResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 가상계좌 결제를 발급부터 입금, 만료, 환불까지 실제 DB, Redis, Temporal에서 확인한다.
 *
 * 토스 스텁은 만료된 계좌를 WAITING_FOR_DEPOSIT로 두고 웹훅도 보내지 않는다. 재조정 작업과 웹훅 처리 작업은 돌지
 * 않게 해 두어, 결과가 워크플로나 테스트가 직접 처리한 웹훅에서만 나온다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.toss.virtual-account-enabled=true",
        "payment.toss.virtual-account-expiry-grace-minutes=0",
        "payment.toss.webhook.enabled=true",
        "payment.toss.webhook.path-token=" + VirtualAccountLifecycleIntegrationTest.WEBHOOK_TOKEN,
        "payment.toss.webhook.retry-fixed-delay-ms=86400000",
        "payment.toss.reconciliation.fixed-delay-ms=86400000",
        "payment.recovery.fixed-delay-ms=86400000",
        "app.marketplace.winner-offer-expiry-fixed-delay-ms=1000",
        // 다른 테스트의 워커는 입금 유예 시간이 달라 같은 작업 큐를 쓰면 안 된다.
        "app.temporal.task-queue=virtual-account-lifecycle"
})
class VirtualAccountLifecycleIntegrationTest extends FullCommerceTestcontainersSupport {

    static final String WEBHOOK_TOKEN = "virtual-account-lifecycle-webhook-token";
    private static final String TICKET_EVENT = "EVT-CONCERT-VIP";
    private static final String ACCOUNT_NUMBER = "X6505636518308";
    private static final String BUYER_ACCOUNT = "1002003004005";

    @org.springframework.boot.test.web.server.LocalServerPort private int port;
    @Autowired private TestRestTemplate restTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private InventoryRepository inventories;
    @Autowired private ResourceReservationService redis;
    @Autowired private TossWebhookService webhooks;
    @Autowired private VirtualAccountDepositService deposits;

    private final String runId = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    private final HttpHeaders seller = headers("SELLER", "CUSTOMER,SELLER");
    private final HttpHeaders buyer = headers("BUYER", "CUSTOMER");
    private final HttpHeaders rival = headers("RIVAL", "CUSTOMER");
    private final HttpHeaders admin = headers("ADMIN", "ADMIN");

    @BeforeEach
    void reset() {
        resetTossStub();
        VIRTUAL_ACCOUNT_DUE.set(OffsetDateTime.now(ZoneOffset.ofHours(9)).plusHours(24).truncatedTo(ChronoUnit.SECONDS));
    }

    @AfterAll
    static void shutdownTossStub() {
        stopTossStub();
    }

    @Test
    void accountIsIssuedAfterTheAuthorizationRecordAndTheDepositWebhookCreatesTheOrder() {
        Sale sale = publish("DROP", 2);
        AtomicReference<Map<String, Object>> committed = new AtomicReference<>();
        ON_CONFIRM.set(orderId -> committed.set(jdbc.queryForMap("select p.status, r.status as hold, r.authorization_state "
                + "from payments p join inventory_reservations r on r.reservation_id = p.reservation_id where p.order_id=?", orderId)));

        Checkout checkout = issueAccount(sale, buyer, "A");

        assertEquals(Map.of("status", "PROCESSING", "hold", "RESERVED", "authorization_state", "STARTED"), committed.get());
        assertStock(sale.productId, 1, 1);
        assertEquals(checkout.intentId, jdbc.queryForObject("select aggregate_id from marketplace_notifications "
                + "where recipient_customer_id=? and notification_type='VIRTUAL_ACCOUNT_ISSUED' and message like ?",
                String.class, customer(buyer), "%" + ACCOUNT_NUMBER + "%"));
        LocalDateTime due = VIRTUAL_ACCOUNT_DUE.get().withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        assertEquals(due, jdbc.queryForObject("select expires_at from inventory_reservations where claimed_intent_id=?",
                LocalDateTime.class, checkout.intentId));

        // 결제 의도의 기한이 지났어도 계좌가 살아 있는 동안에는 진행 중인 결제로 센다.
        jdbc.update("update toss_payment_intents set expires_at = now() - interval '1 minute' where intent_id=?", checkout.intentId);
        ResponseEntity<String> second = post(sale.checkoutPath(), buyer, checkoutBody("A2", 25000, "CREDIT_CARD"), String.class);
        assertEquals(HttpStatus.CONFLICT, second.getStatusCode(), second.getBody());
        assertTrue(second.getBody().contains("PURCHASE_LIMIT_EXCEEDED"), second.getBody());
        ResponseEntity<String> pause = post("/api/c2c/listings/" + sale.listingId + "/pause", seller, null, String.class);
        assertTrue(pause.getStatusCode().is4xxClientError() && pause.getBody().contains("ACTIVE_CHECKOUT_EXISTS"), pause.getBody());

        deposit(checkout.orderId);
        receiveDepositWebhook(checkout.orderId, "DONE");

        assertEquals("PAID", orderStatus(checkout));
        assertEquals("SUCCESS", intentStatus(checkout));
        assertStock(sale.productId, 1, 0);
        CompleteReservationResponse finished = get("/api/payments/toss/intents/" + checkout.intentId, buyer,
                CompleteReservationResponse.class);
        assertEquals("SUCCESS", finished.getStatus());
        assertEquals("VIRTUAL_ACCOUNT", finished.getPayment().getPaymentMethod());
        assertEquals(1, TOSS_CONFIRM_CALLS.get());
        assertEquals(0, TOSS_CANCEL_CALLS.get());
        assertAccountNumberIsNotStoredInPlainText();
    }

    @ParameterizedTest(name = "providerCancelsExpiredAccount={0}")
    @ValueSource(booleans = {true, false})
    void missedDueDateReturnsStockWithoutAnyWebhookAndRefundsALateDeposit(boolean providerCancels) {
        Sale sale = publish("DROP", 1);
        expireAccountsSoon();
        FAIL_CANCEL.set(!providerCancels);
        Checkout checkout = issueAccount(sale, buyer, "A");
        assertStock(sale.productId, 0, 1);
        assertFalse(post(sale.checkoutPath(), rival, checkoutBody("B", 25000, "CREDIT_CARD"), String.class)
                .getStatusCode().is2xxSuccessful());

        awaitTrue("Expired account must release its stock", () -> available(sale.productId) == 1);

        assertStock(sale.productId, 1, 0);
        assertEquals("FAILED", paymentValue(checkout, "status"));
        assertEquals("EXPIRED", paymentValue(checkout, "deposit_close_reason"));
        assertEquals("FAILED", get("/api/payments/toss/intents/" + checkout.intentId, buyer,
                CompleteReservationResponse.class).getStatus());
        assertEquals("FAILED", intentStatus(checkout));
        assertEquals(1, TOSS_CONFIRM_CALLS.get());
        // 계좌를 닫을 때는 환불 계좌를 보내지 않는다. 그 사이 입금됐으면 토스가 거절하게 하기 위해서다.
        assertNull(CANCEL_REQUESTS.get(0).get("refundReceiveAccount"));
        if (providerCancels) {
            assertEquals("CANCELED", tossPayment(checkout.orderId).get("status"));
            return;
        }

        FAIL_CANCEL.set(false);
        CANCEL_REQUESTS.clear();
        deposit(checkout.orderId);
        receiveDepositWebhook(checkout.orderId, "DONE");
        assertEquals("REFUNDED", paymentValue(checkout, "status"));
        assertEquals(1, CANCEL_REQUESTS.size());
        assertEquals(refundReceiveAccount(BUYER_ACCOUNT), CANCEL_REQUESTS.get(0).get("refundReceiveAccount"));
        assertStock(sale.productId, 1, 0);
        assertEquals(0, count("select count(*) from marketplace_orders where order_id=?", checkout.orderId));
    }

    @Test
    void expiredRaffleWinnerAccountPassesTheOfferToTheNextEntrant() throws Exception {
        Sale sale = publish("RAFFLE", 1);
        for (HttpHeaders entrant : List.of(buyer, rival)) {
            post("/api/marketplace/events/" + sale.eventId + "/raffle/entries", entrant,
                    Map.of("idempotencyKey", "VA-ENTRY-" + customer(entrant)), String.class, HttpStatus.CREATED);
        }
        post("/api/marketplace/events/" + sale.eventId + "/raffle/draw", admin, Map.of("winnerCount", 1), String.class, HttpStatus.OK);
        String winnerId = jdbc.queryForObject("select customer_id from raffle_winners where sale_event_id=?", String.class, sale.eventId);
        HttpHeaders winner = customer(buyer).equals(winnerId) ? buyer : rival;
        VIRTUAL_ACCOUNT_DUE.set(OffsetDateTime.now().plusSeconds(12));

        issueAccount("/api/marketplace/events/" + sale.eventId + "/raffle/winner-checkout/toss/intents", winner,
                checkoutBody("A", 25000, "VIRTUAL_ACCOUNT"));
        jdbc.update("update raffle_winners set checkout_expires_at = now() - interval '1 minute' where sale_event_id=?", sale.eventId);

        // 입금될 수 있는 동안에는 만료 작업이 돌아도 기회를 넘기지 않는다.
        Thread.sleep(3000);
        assertEquals("PENDING", jdbc.queryForObject("select checkout_status from raffle_winners where sale_event_id=?",
                String.class, sale.eventId));

        awaitTrue("The next entrant must receive the offer", () -> count(
                "select count(*) from raffle_winners where sale_event_id=? and checkout_status='PENDING' and customer_id<>?",
                sale.eventId, winnerId) == 1);
        assertEquals("EXPIRED", jdbc.queryForObject("select checkout_status from raffle_winners where sale_event_id=? and customer_id=?",
                String.class, sale.eventId, winnerId));
        assertStock(sale.productId, 0, 1);
    }

    @Test
    void cancellingAnUnpaidAccountReopensItsSeat() {
        String seatId = TICKET_EVENT + "-SEAT-0013";
        int stockBefore = available("CONCERT-VIP");
        String holdPath = "/api/marketplace/events/" + TICKET_EVENT + "/tickets/seats/" + seatId + "/hold";
        post("/api/queue/join", buyer, null, String.class, HttpStatus.OK);
        post(holdPath, buyer, null, String.class, HttpStatus.OK);
        Map<String, Object> body = checkoutBody("A", 150000, "VIRTUAL_ACCOUNT");
        body.put("seatId", seatId);
        Checkout checkout = issueAccount("/api/marketplace/events/" + TICKET_EVENT + "/checkout/toss/intents", buyer, body);

        jdbc.update("update toss_payment_intents set expires_at = now() - interval '1 minute' where intent_id=?", checkout.intentId);
        ResponseEntity<String> release = restTemplate.exchange(url(holdPath), HttpMethod.DELETE, new HttpEntity<>(buyer), String.class);
        assertEquals(HttpStatus.CONFLICT, release.getStatusCode(), release.getBody());
        assertEquals(HttpStatus.FORBIDDEN, post("/api/payments/toss/intents/" + checkout.intentId + "/cancel", rival,
                null, String.class).getStatusCode());

        TossPaymentIntentResponse cancelled = post("/api/payments/toss/intents/" + checkout.intentId + "/cancel", buyer,
                null, TossPaymentIntentResponse.class, HttpStatus.OK).getBody();

        assertNotNull(cancelled);
        assertEquals("FAILED", cancelled.getStatus());
        assertEquals("CANCELED", tossPayment(checkout.orderId).get("status"));
        assertEquals("BUYER_CANCELLED", paymentValue(checkout, "deposit_close_reason"));
        assertEquals(1, CANCEL_REQUESTS.size());
        assertNull(CANCEL_REQUESTS.get(0).get("refundReceiveAccount"));
        assertEquals(stockBefore, available("CONCERT-VIP"));
        assertEquals(0, count("select count(*) from inventory_reservations where active_seat_id=?", seatId));
        assertEquals(0, count("select count(*) from refunds r join payments p on p.payment_id=r.payment_id where p.order_id=?",
                checkout.orderId));
        post("/api/queue/join", rival, null, String.class, HttpStatus.OK);
        post(holdPath, rival, null, String.class, HttpStatus.OK);
    }

    @Test
    void depositedOrderIsRefundedToTheBuyersAccountOnceTheAccountIsCorrected() {
        Sale sale = publish("DROP", 1);
        Checkout checkout = payByDeposit(sale);
        String orderId = marketplaceOrderId(checkout);
        REJECTED_REFUND_ACCOUNT.set(BUYER_ACCOUNT);

        post("/api/c2c/orders/" + orderId + "/cancellations", buyer, Map.of("reason", "변심"), String.class, HttpStatus.ACCEPTED);

        assertEquals("REFUND_FAILED", paymentValue(checkout, "status"));
        assertTrue(orderFor(buyer, orderId).get("refundAccountRequired").equals(true));
        assertEquals(1, count("select count(*) from marketplace_notifications where recipient_customer_id=? "
                + "and notification_type='REFUND_ACCOUNT_REQUIRED'", customer(buyer)));
        assertEquals(0, available(sale.productId));

        String correctionPath = "/api/payments/toss/orders/" + checkout.orderId + "/refund-account";
        Map<String, Object> corrected = Map.of("bankCode", "004", "accountNumber", "999-888-777666", "holderName", "구매자");
        assertEquals(HttpStatus.FORBIDDEN, put(correctionPath, rival, corrected).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, put(correctionPath, buyer,
                Map.of("bankCode", "004", "accountNumber", "12", "holderName", "구매자")).getStatusCode());
        // 같은 계좌를 다시 보내면 토스에 다시 요청하지 않는다.
        assertEquals(HttpStatus.OK, put(correctionPath, buyer, buyerAccount()).getStatusCode());
        assertEquals(1, CANCEL_REQUESTS.size());

        assertEquals(HttpStatus.OK, put(correctionPath, buyer, corrected).getStatusCode());

        assertEquals(2, CANCEL_REQUESTS.size());
        assertEquals(refundReceiveAccount(BUYER_ACCOUNT), CANCEL_REQUESTS.get(0).get("refundReceiveAccount"));
        assertEquals(Map.of("bank", "06", "accountNumber", "999888777666", "holderName", "구매자"),
                CANCEL_REQUESTS.get(1).get("refundReceiveAccount"));
        assertFalse(CANCEL_REQUESTS.get(0).get("idempotencyKey").equals(CANCEL_REQUESTS.get(1).get("idempotencyKey")));
        assertEquals("REFUNDED", paymentValue(checkout, "status"));
        assertEquals("REFUNDED", orderStatus(checkout));
        assertEquals("COMPLETED", jdbc.queryForObject("select status from marketplace_order_cancellations where marketplace_order_id=?",
                String.class, orderId));
        assertStock(sale.productId, 1, 0);
        assertEquals(false, orderFor(buyer, orderId).get("refundAccountRequired"));
    }

    @Test
    void reversedDepositBlocksShipmentAndPayoutUntilTheMoneyReturns() {
        Sale sale = publish("DROP", 1);
        Checkout checkout = payByDeposit(sale);
        String orderId = marketplaceOrderId(checkout);

        reverseDeposit(checkout.orderId);
        receiveDepositWebhook(checkout.orderId, "WAITING_FOR_DEPOSIT");

        assertEquals("WAITING_FOR_DEPOSIT", paymentValue(checkout, "status"));
        assertEquals(true, orderFor(buyer, orderId).get("depositReversed"));
        ResponseEntity<String> blocked = ship(sale, orderId);
        assertEquals(HttpStatus.CONFLICT, blocked.getStatusCode(), blocked.getBody());
        assertEquals("PAID", orderStatus(checkout));
        assertEquals("HELD", payoutStatus(orderId));
        assertEquals(0, available(sale.productId));

        deposit(checkout.orderId);
        receiveDepositWebhook(checkout.orderId, "DONE");

        assertEquals("APPROVED", paymentValue(checkout, "status"));
        assertEquals(false, orderFor(buyer, orderId).get("depositReversed"));
        ResponseEntity<String> shipped = ship(sale, orderId);
        assertEquals(HttpStatus.OK, shipped.getStatusCode(), shipped.getBody());
        assertEquals(0, TOSS_CANCEL_CALLS.get());
    }

    @Test
    void reversedDepositThatNeverReturnsCancelsTheOrderWithoutARefund() {
        Sale sale = publish("DROP", 1);
        VIRTUAL_ACCOUNT_DUE.set(OffsetDateTime.now().plusSeconds(20));
        Checkout checkout = payByDeposit(sale);
        String orderId = marketplaceOrderId(checkout);

        // 입금이 취소됐다는 웹훅도 놓쳤다. 다시 조회할 시각이 되면 스스로 찾아낸다.
        reverseDeposit(checkout.orderId);
        awaitTrue("Unpaid order must be cancelled after the due date", () -> {
            jdbc.update("update payments set deposit_recheck_at = now() - interval '1 second' where order_id=? and deposit_recheck_at is not null",
                    checkout.orderId);
            deposits.recheckDue();
            return "CANCELLED".equals(orderStatus(checkout));
        });

        assertEquals("FAILED", paymentValue(checkout, "status"));
        assertEquals("REVERSED", paymentValue(checkout, "deposit_close_reason"));
        assertStock(sale.productId, 1, 0);
        assertEquals("CANCELLED", payoutStatus(orderId));
        assertEquals(0, count("select count(*) from refunds r join payments p on p.payment_id=r.payment_id where p.order_id=?",
                checkout.orderId));
        assertTrue(ship(sale, orderId).getStatusCode().is4xxClientError());
    }

    @Test
    void accountChosenInTheTossWindowForACardCheckoutIsClosed() {
        Sale sale = publish("DROP", 1);
        Checkout checkout = createIntent(sale.checkoutPath(), buyer, checkoutBody("A", 25000, "CREDIT_CARD"));

        ResponseEntity<CompleteReservationResponse> confirmed = confirm(checkout, buyer);

        assertFalse(confirmed.getStatusCode() == HttpStatus.OK, "A closed account is not a paid order");
        awaitTrue("Rejected account must release its stock", () -> available(sale.productId) == 1);
        CompleteReservationResponse finished = get("/api/payments/toss/intents/" + checkout.intentId, buyer,
                CompleteReservationResponse.class);
        assertEquals("FAILED", finished.getStatus());
        assertTrue(finished.getMessage().contains("선택한 결제수단과 다른 가상계좌"), finished.getMessage());
        assertEquals("METHOD_MISMATCH", paymentValue(checkout, "deposit_close_reason"));
        assertEquals("CANCELED", tossPayment(checkout.orderId).get("status"));
        assertNull(jdbc.queryForObject("select virtual_account_number from toss_payment_intents where intent_id=?",
                String.class, checkout.intentId), "A rejected account must never be shown to the buyer");
        assertStock(sale.productId, 1, 0);
    }

    @Test
    void lostIssueResponseIsLookedUpSoTheBuyerStillGetsTheAccountNumber() {
        Sale sale = publish("DROP", 1);
        DROP_CONFIRM_RESPONSE.set(true);
        Checkout checkout = createIntent(sale.checkoutPath(), buyer, checkoutBody("A", 25000, "VIRTUAL_ACCOUNT"));

        assertEquals(HttpStatus.ACCEPTED, confirm(checkout, buyer).getStatusCode());
        assertEquals(ACCOUNT_NUMBER, awaitAccount(checkout, buyer).getPayment().getVirtualAccountNumber());
        assertEquals(1, TOSS_CONFIRM_CALLS.get());
        assertStock(sale.productId, 0, 1);
    }

    @ParameterizedTest(name = "method={0} stock={1}")
    @CsvSource({"VIRTUAL_ACCOUNT,1", "VIRTUAL_ACCOUNT,0", "CREDIT_CARD,1"})
    void genericCheckoutHoldsStockBeforeAuthorization(String method, int stock) {
        if ("CREDIT_CARD".equals(method)) VIRTUAL_ACCOUNT_DUE.set(null);
        String productId = "VA-GENERIC-" + UUID.randomUUID();
        jdbc.update("insert into products (id, name, description, price, category, created_at, updated_at) "
                + "values (?, 'VA', 'VA', 25000, 'TEST', now(), now())", productId);
        inventories.saveAndFlush(Inventory.builder().productId(productId)
                .totalQuantity(1).availableQuantity(stock).reservedQuantity(0).build());
        redis.initializeResource("inventory:" + productId, 1, stock);
        Map<String, Object> body = new HashMap<>(Map.of("productId", productId, "quantity", 1,
                "idempotencyKey", "VA-GENERIC-" + runId, "clientId", "va-it"));
        body.put("paymentInfo", paymentInfo(25000, method));
        Checkout checkout = createIntent("/api/payments/toss/intents", buyer, body);

        ResponseEntity<CompleteReservationResponse> confirmed = confirm(checkout, buyer);

        if (stock == 0) {
            assertEquals(HttpStatus.BAD_REQUEST, confirmed.getStatusCode());
            assertEquals(0, TOSS_CONFIRM_CALLS.get(), "No account may be issued without stock");
            return;
        }
        if ("VIRTUAL_ACCOUNT".equals(method)) {
            assertEquals(HttpStatus.ACCEPTED, confirmed.getStatusCode());
            awaitAccount(checkout, buyer);
            assertStock(productId, 0, 1);
            deposit(checkout.orderId);
            receiveDepositWebhook(checkout.orderId, "DONE");
        }
        awaitTrue("Paid checkout must finish", () -> "SUCCESS".equals(get("/api/payments/toss/intents/" + checkout.intentId,
                buyer, CompleteReservationResponse.class).getStatus()));
        assertEquals("SUCCESS", intentStatus(checkout));
        assertStock(productId, 0, 0);
    }

    @Test
    void refundAccountIsRequiredBeforeAnAccountCanBeIssued() {
        Sale sale = publish("DROP", 1);
        Map<String, Object> body = checkoutBody("A", 25000, "VIRTUAL_ACCOUNT");
        body.put("paymentInfo", Map.of("amount", 25000, "currency", "KRW", "paymentMethod", "VIRTUAL_ACCOUNT"));

        ResponseEntity<String> rejected = post(sale.checkoutPath(), buyer, body, String.class);

        assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode(), rejected.getBody());
        assertTrue(rejected.getBody().contains("REFUND_ACCOUNT_REQUIRED"), rejected.getBody());
        assertStock(sale.productId, 1, 0);
    }

    // ---- 시나리오 도우미

    private record Sale(String sellerId, String listingId, String productId, String eventId) {
        String checkoutPath() {
            return "/api/marketplace/events/" + eventId + "/checkout/toss/intents";
        }
    }

    private record Checkout(String intentId, String orderId, Object amount, String paymentKey) {
    }

    private void expireAccountsSoon() {
        VIRTUAL_ACCOUNT_DUE.set(OffsetDateTime.now().plusSeconds(8));
    }

    private Checkout payByDeposit(Sale sale) {
        Checkout checkout = issueAccount(sale, buyer, "A");
        deposit(checkout.orderId);
        receiveDepositWebhook(checkout.orderId, "DONE");
        assertEquals("PAID", orderStatus(checkout));
        return checkout;
    }

    private Checkout issueAccount(Sale sale, HttpHeaders customer, String key) {
        return issueAccount(sale.checkoutPath(), customer, checkoutBody(key, 25000, "VIRTUAL_ACCOUNT"));
    }

    private Checkout issueAccount(String path, HttpHeaders customer, Map<String, Object> body) {
        Checkout checkout = createIntent(path, customer, body);
        ResponseEntity<CompleteReservationResponse> confirmed = confirm(checkout, customer);
        assertEquals(HttpStatus.ACCEPTED, confirmed.getStatusCode());
        assertEquals(ACCOUNT_NUMBER, awaitAccount(checkout, customer).getPayment().getVirtualAccountNumber());
        return checkout;
    }

    /** 승인 응답은 발급을 다 기다리지 못하면 PENDING으로 먼저 돌아온다. 화면처럼 상태를 다시 물어본다. */
    private CompleteReservationResponse awaitAccount(Checkout checkout, HttpHeaders customer) {
        AtomicReference<CompleteReservationResponse> latest = new AtomicReference<>();
        awaitTrue("The account must be issued", () -> {
            latest.set(get("/api/payments/toss/intents/" + checkout.intentId, customer, CompleteReservationResponse.class));
            return "WAITING_FOR_DEPOSIT".equals(latest.get().getStatus());
        });
        return latest.get();
    }

    private Checkout createIntent(String path, HttpHeaders customer, Map<String, Object> body) {
        TossPaymentIntentResponse intent = post(path, customer, body, TossPaymentIntentResponse.class, HttpStatus.OK).getBody();
        assertNotNull(intent);
        return new Checkout(intent.getIntentId(), intent.getOrderId(), intent.getAmount(), "pay_va_" + intent.getOrderId());
    }

    private ResponseEntity<CompleteReservationResponse> confirm(Checkout checkout, HttpHeaders customer) {
        return post("/api/payments/toss/confirm", customer, Map.of("intentId", checkout.intentId, "paymentKey", checkout.paymentKey,
                "orderId", checkout.orderId, "amount", checkout.amount), CompleteReservationResponse.class);
    }

    private void receiveDepositWebhook(String orderId, String status) {
        post("/api/payments/toss/webhooks/" + WEBHOOK_TOKEN, new HttpHeaders(), Map.of(
                "createdAt", OffsetDateTime.now().toString(), "secret", "secret", "orderId", orderId, "status", status,
                "transactionKey", "deposit-transaction"), String.class, HttpStatus.OK);
        webhooks.processPendingEvents();
        assertEquals(0, count("select count(*) from toss_webhook_events where order_id=? and processing_status<>'SUCCEEDED'", orderId));
    }

    private Sale publish(String saleType, int stock) {
        String sellerId = String.valueOf(post("/api/me/seller-profile", seller,
                Map.of("displayName", "VA Seller " + runId), Map.class, HttpStatus.CREATED).getBody().get("sellerId"));
        post("/api/c2c/seller/verification", seller, Map.of("evidenceRef", "va://" + runId, "note", "VA"), String.class, HttpStatus.OK);
        post("/api/admin/operations/queues/sellerVerifications/items/" + sellerId + "/actions/approve", admin,
                Map.of("note", "VA"), String.class, HttpStatus.OK);
        Map<?, ?> listing = post("/api/c2c/listings", seller, Map.of("name", "VA Item " + runId, "description", "Virtual account test",
                "price", 25000, "category", "OTHER", "quantity", stock, "itemCondition", "GOOD", "authenticityNote", "VA"),
                Map.class, HttpStatus.CREATED).getBody();
        String listingId = String.valueOf(listing.get("listingId"));
        upload(listingId, "PRODUCT_IMAGE", "front.png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3});
        upload(listingId, "AUTHENTICITY_EVIDENCE", "receipt.pdf", "%PDF-1.7 va".getBytes(StandardCharsets.US_ASCII));
        post("/api/c2c/listings/" + listingId + "/submit", seller, null, String.class, HttpStatus.OK);
        post("/api/admin/operations/queues/listingReviews/items/" + listingId + "/actions/approve", admin,
                Map.of("note", "VA"), String.class, HttpStatus.OK);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Map<?, ?> event = post("/api/c2c/listings/" + listingId + "/sale-events", seller, Map.of("saleType", saleType, "price", 25000,
                "stockQuantity", stock, "maxQuantityPerCustomer", 1, "activationMode", "IMMEDIATE",
                "startsAt", now.minusMinutes(1).toString(), "endsAt", now.plusHours(2).toString()), Map.class, HttpStatus.CREATED).getBody();
        return new Sale(sellerId, listingId, String.valueOf(listing.get("productId")), String.valueOf(event.get("saleEventId")));
    }

    private void upload(String listingId, String mediaType, String filename, byte[] content) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("mediaType", mediaType);
        body.add("files", new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        HttpHeaders multipart = new HttpHeaders();
        multipart.putAll(seller);
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        post("/api/c2c/listings/" + listingId + "/media", multipart, body, String.class, HttpStatus.CREATED);
    }

    private ResponseEntity<String> ship(Sale sale, String orderId) {
        return restTemplate.exchange(url("/api/sellers/" + sale.sellerId + "/orders/" + orderId + "/fulfillment"), HttpMethod.PATCH,
                new HttpEntity<>(Map.of("fulfillmentStatus", "SHIPPED", "trackingCarrier", "E2E", "trackingNumber", "TRACK-1"), seller),
                String.class);
    }

    private Map<String, Object> checkoutBody(String key, int amount, String paymentMethod) {
        Map<String, Object> body = new HashMap<>(Map.of("quantity", 1, "idempotencyKey", "VA-" + runId + "-" + key,
                "correlationId", "VA-" + runId, "clientId", "va-it",
                "shippingInfo", Map.of("recipientName", "구매자", "postalCode", "04524", "address", "서울", "method", "PARCEL",
                        "contactPhone", "010-0000-0000")));
        body.put("paymentInfo", paymentInfo(amount, paymentMethod));
        return body;
    }

    private Map<String, Object> paymentInfo(int amount, String paymentMethod) {
        Map<String, Object> payment = new HashMap<>(Map.of("amount", amount, "currency", "KRW", "paymentMethod", paymentMethod));
        if ("VIRTUAL_ACCOUNT".equals(paymentMethod)) payment.put("refundAccount", buyerAccount());
        return payment;
    }

    private Map<String, Object> buyerAccount() {
        return Map.of("bankCode", "088", "accountNumber", BUYER_ACCOUNT, "holderName", "구매자");
    }

    private Map<String, Object> refundReceiveAccount(String number) {
        return Map.of("bank", "88", "accountNumber", number, "holderName", "구매자");
    }

    private void assertAccountNumberIsNotStoredInPlainText() {
        assertEquals(0, count("select count(*) from toss_payment_intents t where cast(row_to_json(t) as text) like ?", "%" + BUYER_ACCOUNT + "%"));
        assertEquals(0, count("select count(*) from outbox_events e where cast(row_to_json(e) as text) like ?", "%" + BUYER_ACCOUNT + "%"));
    }

    private void assertStock(String productId, int available, int reserved) {
        var inventory = inventories.findById(productId).orElseThrow();
        assertEquals(available, inventory.getAvailableQuantity(), "DB available");
        assertEquals(reserved, inventory.getReservedQuantity(), "DB reserved");
        Map<String, Object> projection = redis.getResourceStatus("inventory:" + productId);
        assertEquals(available, Integer.parseInt(String.valueOf(projection.get("available"))), "Redis available");
        assertEquals(reserved, Integer.parseInt(String.valueOf(projection.get("reserved"))), "Redis reserved");
    }

    private int available(String productId) {
        return inventories.findById(productId).orElseThrow().getAvailableQuantity();
    }

    private String paymentValue(Checkout checkout, String column) {
        return jdbc.queryForObject("select " + column + " from payments where order_id=?", String.class, checkout.orderId);
    }

    private String intentStatus(Checkout checkout) {
        return jdbc.queryForObject("select status from toss_payment_intents where intent_id=?", String.class, checkout.intentId);
    }

    private String orderStatus(Checkout checkout) {
        return jdbc.queryForObject("select status from marketplace_orders where order_id=?", String.class, checkout.orderId);
    }

    private String marketplaceOrderId(Checkout checkout) {
        return jdbc.queryForObject("select marketplace_order_id from marketplace_orders where order_id=?", String.class, checkout.orderId);
    }

    private String payoutStatus(String orderId) {
        return jdbc.queryForObject("select status from seller_payouts where source_id=?", String.class, orderId);
    }

    private Map<?, ?> orderFor(HttpHeaders customer, String orderId) {
        List<?> orders = get("/api/marketplace/customers/" + customer(customer) + "/orders", customer, List.class);
        return orders.stream().map(order -> (Map<?, ?>) order)
                .filter(order -> orderId.equals(order.get("marketplaceOrderId"))).findFirst().orElseThrow();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private void awaitTrue(String message, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(300).toNanos());
        }
        throw new AssertionError(message);
    }

    private HttpHeaders headers(String role, String roles) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tenant-Id", "everysale-e2e");
        headers.set("X-Partner-Id", "commerce-e2e");
        headers.set("X-EverySale-User-Id", "USER-VA-" + role + "-" + runId);
        headers.set("X-EverySale-Customer-Id", "CUST-VA-" + role + "-" + runId);
        headers.set("X-EverySale-Roles", roles);
        return headers;
    }

    private String customer(HttpHeaders headers) {
        return headers.getFirst("X-EverySale-Customer-Id");
    }

    private <T> ResponseEntity<T> post(String path, HttpHeaders headers, Object body, Class<T> type) {
        return restTemplate.exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, headers), type);
    }

    private <T> ResponseEntity<T> post(String path, HttpHeaders headers, Object body, Class<T> type, HttpStatus expected) {
        ResponseEntity<T> response = post(path, headers, body, type);
        assertEquals(expected, response.getStatusCode(), () -> "Unexpected response for POST " + path + ": " + response.getBody());
        return response;
    }

    private ResponseEntity<String> put(String path, HttpHeaders headers, Object body) {
        return restTemplate.exchange(url(path), HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
    }

    private <T> T get(String path, HttpHeaders headers, Class<T> type) {
        ResponseEntity<T> response = restTemplate.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), type);
        assertEquals(HttpStatus.OK, response.getStatusCode(), () -> "Unexpected response for GET " + path);
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
