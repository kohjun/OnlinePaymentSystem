package com.example.payment;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.MarketplaceCheckoutException;
import com.example.payment.application.service.StandbyQueueService;
import com.example.payment.application.service.TicketingService;
import com.example.payment.application.service.TossPaymentIntentService;
import com.example.payment.application.temporal.CompleteReservationActivitiesImpl;
import com.example.payment.application.temporal.ReservationWorkflowCommand;
import com.example.payment.application.temporal.ReservationWorkflowStepResult;
import com.example.payment.domain.model.marketplace.MarketplaceCheckoutType;
import com.example.payment.infrastructure.security.CommerceActor;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.request.MarketplaceCheckoutRequest;
import com.example.payment.presentation.dto.response.TossPaymentIntentResponse;
import com.example.payment.scheduler.TossIntentExpiryJob;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 결제가 끝난 좌석이 다시 판매되던 문제의 회귀 테스트.
 *
 * Redis 좌석 선점은 결제가 끝나면 지워진다. 그 뒤에도 좌석을 막는 것은 재고 선점 행의 seat_id뿐이므로,
 * 결제 의도를 만드는 실제 경로에서 그 값이 저장되는지부터 확인한다. 각 테스트는 서로 다른 좌석을 쓴다.
 * Temporal 결제와 환불까지 이어지는 시나리오는 CommerceLifecycleHttpIntegrationTest에 있다.
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = "payment.toss.client-key=test_ck_ticket_seat")
class TicketSeatResaleIntegrationTest extends TestcontainersIntegrationSupport {

    private static final String EVENT = "EVT-CONCERT-VIP";
    private static final String PRODUCT = "CONCERT-VIP";

    @Autowired private StandbyQueueService queue;
    @Autowired private TicketingService ticketing;
    @Autowired private TossPaymentIntentService intents;
    @Autowired private TossIntentExpiryJob expiryJob;
    @Autowired private InventoryHoldService holds;
    @Autowired private ResourceReservationService resources;
    @Autowired private CompleteReservationActivitiesImpl saga;
    @Autowired private JdbcTemplate jdbc;

    private final String runId = UUID.randomUUID().toString().substring(0, 8);

    @Test
    void paidSeatStaysSoldAndCannotBeBoughtAgain() {
        String seat = seat(1);
        TossPaymentIntentResponse intent = checkout("A", seat);
        assertEquals("HELD", status(seat));

        pay(command("A", seat, intent));
        ticketing.completeCheckout(EVENT, seat, customer("A"));

        assertEquals("SOLD", status(seat));
        assertRejected("SEAT_ALREADY_RESERVED", () -> hold("B", seat));
        assertRejected("SEAT_ALREADY_RESERVED", () -> createIntent("B", seat));
        assertEquals(1, activeSeatRows(seat));
    }

    @Test
    void concurrentHoldsForOneSeatKeepExactlyOneAndReturnTheRest() throws Exception {
        String seat = seat(2);
        int contenders = 6;
        int dbBefore = availableInDatabase();
        int redisBefore = availableInRedis();
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(contenders);
        List<Future<Boolean>> attempts = new ArrayList<>();
        try {
            for (int index = 0; index < contenders; index++) {
                String id = "SEAT-RACE-" + runId + "-" + index;
                Callable<Boolean> attempt = () -> {
                    start.await();
                    try {
                        holds.hold(id, PRODUCT, customer(id), 1, LocalDateTime.now().plusMinutes(10),
                                "DIRECT_INTENT", "TOSS_INTENT", id, seat);
                        return true;
                    } catch (InventoryHoldService.SeatAlreadyReservedException taken) {
                        return false;
                    }
                };
                attempts.add(executor.submit(attempt));
            }
            start.countDown();
            int winners = 0;
            for (Future<Boolean> attempt : attempts) if (attempt.get()) winners++;
            assertEquals(1, winners);
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, activeSeatRows(seat));
        assertEquals(dbBefore - 1, availableInDatabase());
        assertEquals(redisBefore - 1, availableInRedis());
        // 좌석 경합은 재고 불일치가 아니므로 운영자 확인 목록을 채우지 않는다.
        assertEquals(0, jdbc.queryForObject("select count(*) from inventory_sync_issues where reservation_id like ?",
                Integer.class, "SEAT-RACE-" + runId + "%"));
    }

    @Test
    void cancelledAndExpiredCheckoutsReopenTheSeat() {
        String seat = seat(3);
        TossPaymentIntentResponse cancelled = checkout("A", seat);
        assertEquals(1, activeSeatRows(seat));
        // 결제창을 닫고 돌아온 본인은 자기 좌석을 다시 눌러도 거절되지 않는다.
        hold("A", seat);
        intents.cancelReadyIntent(cancelled.getIntentId());
        assertEquals("AVAILABLE", status(seat));

        TossPaymentIntentResponse expired = checkout("B", seat);
        assertEquals(1, activeSeatRows(seat));
        jdbc.update("update toss_payment_intents set expires_at = now() - interval '1 hour' where intent_id = ?",
                expired.getIntentId());
        expiryJob.releaseExpiredReadyIntents();
        assertEquals("AVAILABLE", status(seat));
        assertEquals(0, activeSeatRows(seat));

        checkout("C", seat);
        assertEquals("HELD", status(seat));
    }

    @Test
    void holdSavedWithoutSeatClaimsItBeforePayment() {
        String seat = seat(5);
        TossPaymentIntentResponse intent = checkout("A", seat);
        forgetSeat(intent);

        assertTrue(saga.reserveInventory(command("A", seat, intent)).isSuccess());

        assertEquals(seat, jdbc.queryForObject(
                "select active_seat_id from inventory_reservations where reservation_id = ?",
                String.class, reservationId(intent)));
    }

    @Test
    void holdSavedWithoutSeatIsRefusedBeforePaymentWhenTheSeatIsSold() {
        String sold = seat(6);
        pay(command("A", sold, checkout("A", sold)));
        TossPaymentIntentResponse late = checkout("B", seat(7));
        forgetSeat(late);
        ReservationWorkflowCommand command = command("B", sold, late);
        int dbBefore = availableInDatabase();

        assertThrows(DataIntegrityViolationException.class, () -> saga.reserveInventory(command));
        // 워크플로는 이 실패를 결제 전 취소로 처리한다.
        saga.cancelOrder(command, "reservation/order creation unavailable");
        saga.cancelReservation(command, "reservation/order creation unavailable");

        assertEquals("CANCELLED", jdbc.queryForObject(
                "select status from inventory_reservations where reservation_id = ?", String.class, reservationId(late)));
        assertEquals(dbBefore + 1, availableInDatabase());
        assertEquals(1, activeSeatRows(sold));
    }

    @Test
    void paymentThatStartedWithoutSeatIsConfirmedOnlyWhenTheSeatIsStillFree() {
        // 배포 시점에 이미 결제 중이던 선점은 좌석을 확보하는 첫 단계를 지나왔다.
        String free = seat(8);
        TossPaymentIntentResponse lucky = checkout("A", free);
        forgetSeat(lucky);
        ReservationWorkflowCommand first = command("A", free, lucky);
        assertStep(saga.createOrder(first));
        assertStep(saga.processPayment(first));
        assertStep(saga.confirmInventory(first));
        assertEquals("SOLD", status(free));

        TossPaymentIntentResponse late = checkout("B", seat(9));
        forgetSeat(late);
        ReservationWorkflowCommand second = command("B", free, late);
        assertStep(saga.createOrder(second));
        assertStep(saga.processPayment(second));

        // 이 예외를 받은 워크플로는 결제를 환불하고 선점을 취소한다.
        assertThrows(DataIntegrityViolationException.class, () -> saga.confirmInventory(second));
        assertEquals("RESERVED", jdbc.queryForObject(
                "select status from inventory_reservations where reservation_id = ?", String.class, reservationId(late)));
        assertEquals(1, activeSeatRows(free));
        assertEquals(0, jdbc.queryForObject("select count(*) from inventory_sync_issues where reservation_id = ?",
                Integer.class, reservationId(late)));
    }

    private TossPaymentIntentResponse checkout(String buyer, String seat) {
        hold(buyer, seat);
        return createIntent(buyer, seat);
    }

    private void hold(String buyer, String seat) {
        queue.join(customer(buyer));
        queue.promoteAllTenants();
        ticketing.hold(EVENT, seat, customer(buyer));
    }

    private TossPaymentIntentResponse createIntent(String buyer, String seat) {
        MarketplaceCheckoutRequest request = new MarketplaceCheckoutRequest();
        request.setQuantity(1);
        request.setSeatId(seat);
        request.setIdempotencyKey("SEAT-" + customer(buyer) + "-" + seat);
        request.setPaymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                .currency("KRW").paymentMethod("CREDIT_CARD").build());
        return intents.createMarketplaceIntent(EVENT, MarketplaceCheckoutType.DIRECT,
                new CommerceActor("USER-" + customer(buyer), customer(buyer)), request);
    }

    private ReservationWorkflowCommand command(String buyer, String seat, TossPaymentIntentResponse intent) {
        CompleteReservationRequest request = CompleteReservationRequest.builder()
                .productId(PRODUCT).customerId(customer(buyer)).quantity(1).seatId(seat)
                .idempotencyKey("SEAT-" + customer(buyer))
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(intent.getAmount()).currency("KRW").paymentMethod("CREDIT_CARD")
                        .tossOrderId(intent.getOrderId()).tossIntentId(intent.getIntentId()).build())
                .build();
        return ReservationWorkflowCommand.from("WF-" + intent.getIntentId(), reservationId(intent),
                intent.getOrderId(), "PAY-" + intent.getIntentId(), request);
    }

    /** CompleteReservationWorkflowImpl이 부르는 순서 그대로다. */
    private void pay(ReservationWorkflowCommand command) {
        assertStep(saga.reserveInventory(command));
        assertStep(saga.createOrder(command));
        assertStep(saga.processPayment(command));
        assertStep(saga.confirmInventory(command));
        assertStep(saga.markOrderPaid(command));
    }

    private void assertStep(ReservationWorkflowStepResult step) {
        assertTrue(step.isSuccess(), step.getMessage());
    }

    private void assertRejected(String code, Runnable action) {
        MarketplaceCheckoutException error = assertThrows(MarketplaceCheckoutException.class, action::run);
        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals(code, error.getCode());
    }

    /** 수정 전 버전이 남긴 선점처럼 좌석을 지운다. */
    private void forgetSeat(TossPaymentIntentResponse intent) {
        assertEquals(1, jdbc.update("update inventory_reservations set seat_id = null, active_seat_id = null"
                + " where reservation_id = ?", reservationId(intent)));
        assertNull(jdbc.queryForObject("select seat_id from inventory_reservations where reservation_id = ?",
                String.class, reservationId(intent)));
    }

    private String status(String seat) {
        return ticketing.getSeats(EVENT, "CUST-OBSERVER").getSeats().stream()
                .filter(candidate -> candidate.getSeatId().equals(seat)).findFirst().orElseThrow().getStatus();
    }

    private int activeSeatRows(String seat) {
        return jdbc.queryForObject("select count(*) from inventory_reservations where seat_id = ?"
                + " and status in ('RESERVED', 'CONFIRMED')", Integer.class, seat);
    }

    private int availableInDatabase() {
        return jdbc.queryForObject("select available_quantity from inventory where product_id = ?", Integer.class, PRODUCT);
    }

    private int availableInRedis() {
        return Integer.parseInt(String.valueOf(resources.getResourceStatus("inventory:" + PRODUCT).get("available")));
    }

    private String reservationId(TossPaymentIntentResponse intent) {
        return "INTENT-HOLD-" + intent.getIntentId();
    }

    private String customer(String buyer) {
        return "CUST-SEAT-" + runId + "-" + buyer;
    }

    private String seat(int number) {
        return EVENT + "-SEAT-" + String.format("%04d", number);
    }
}
