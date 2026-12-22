package com.example.payment;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** V52는 좌석 없이 저장된 기존 판매를 채우되, 이미 중복 판매된 좌석 때문에 배포가 멈추면 안 된다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class TicketSeatBackfillMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Test
    void backfillsSeatsAndSurfacesSeatsThatWereAlreadySoldTwice() {
        migrateTo("51");
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        try {
            // 상품·판매 이벤트는 이 마이그레이션과 무관하므로 외래 키 검사 없이 필요한 행만 넣는다.
            jdbc.execute("set session_replication_role = replica");
            sale(jdbc, "SOLD", "SEAT-1", "CONFIRMED", "PAID", 1);
            sale(jdbc, "PENDING", "SEAT-2", "RESERVED", null, 1);
            sale(jdbc, "RELEASED", "SEAT-3", "CANCELLED", null, 1);
            sale(jdbc, "GOODS", null, "CONFIRMED", "PAID", 1);
            // 같은 좌석이 두 번 팔렸다. 먼저 산 쪽이 좌석을 갖는다.
            sale(jdbc, "FIRST", "SEAT-4", "CONFIRMED", "PAID", 1);
            sale(jdbc, "SECOND", "SEAT-4", "CONFIRMED", "PAID", 2);
            // 먼저 산 쪽이 이미 환불됐다면 좌석은 유효한 구매자의 것이고, 확인할 일도 없다.
            // 환불된 건의 seat_id도 남긴다. 발급이 끝난 티켓은 환불해도 좌석을 다시 팔지 않는다.
            sale(jdbc, "REFUNDED", "SEAT-5", "CONFIRMED", "REFUNDED", 1);
            sale(jdbc, "REBOUGHT", "SEAT-5", "CONFIRMED", "PAID", 2);
            // 팔린 좌석에 결제 전 선점이 하나 더 있다. 먼저 만들어졌어도 결제한 쪽이 좌석을 갖고,
            // 나머지는 결제 직전에 거절되도록 비워 둔다. 중복 판매가 아니므로 확인 목록에 올리지 않는다.
            sale(jdbc, "UNPAID", "SEAT-6", "RESERVED", null, 1);
            sale(jdbc, "OWNER", "SEAT-6", "CONFIRMED", "PAID", 2);
            // 결제가 시작된 선점은 아직 RESERVED여도 미결제 선점보다 앞선다. 둘 다 결제 중이면 진 쪽도
            // 좌석을 계속 막아야, 이긴 쪽 결제가 거절된 뒤에 좌석이 다시 팔리지 않는다.
            sale(jdbc, "IDLE", "SEAT-8", "RESERVED", null, 1);
            sale(jdbc, "PAYING-A", "SEAT-8", "RESERVED", null, 2);
            sale(jdbc, "PAYING-B", "SEAT-8", "RESERVED", null, 3);
            jdbc.update("update inventory_reservations set authorization_state = 'STARTED', authorization_started_at = now()"
                    + " where reservation_id in ('RES-PAYING-A', 'RES-PAYING-B')");
            // V51 이전에 시작된 결제는 선점에 표시가 없고 payments에만 남아 있다.
            sale(jdbc, "IDLE-OLD", "SEAT-10", "RESERVED", null, 1);
            sale(jdbc, "OLD-PAYING-A", "SEAT-10", "RESERVED", null, 2);
            sale(jdbc, "OLD-PAYING-B", "SEAT-10", "RESERVED", null, 3);
            payment(jdbc, "IDLE-OLD", "FAILED");
            payment(jdbc, "OLD-PAYING-A", "UNKNOWN");
            payment(jdbc, "OLD-PAYING-B", "PROCESSING");
            // 정산만 취소된 주문은 환불되지 않았으므로, 좌석은 유효한 구매자가 갖고 운영자가 확인한다.
            sale(jdbc, "UNREFUNDED", "SEAT-11", "CONFIRMED", "CANCELLED", 1);
            sale(jdbc, "VALID", "SEAT-11", "CONFIRMED", "PAID", 2);
            // 환불된 좌석은 다시 팔지 않으므로 결제 전 선점이 가져가지 못한다.
            sale(jdbc, "REFUNDED-ONLY", "SEAT-12", "CONFIRMED", "REFUNDED", 2);
            sale(jdbc, "WAITING", "SEAT-12", "RESERVED", null, 1);
            // 좌석을 이미 제대로 가진 선점이 있으면 뒤에 팔린 건이 빼앗거나 마이그레이션을 멈추지 않는다.
            sale(jdbc, "SEATED", "SEAT-9", "CONFIRMED", "PAID", 2);
            jdbc.update("update inventory_reservations set seat_id = 'SEAT-9', active_seat_id = 'SEAT-9'"
                    + " where reservation_id = 'RES-SEATED'");
            sale(jdbc, "LATE", "SEAT-9", "CONFIRMED", "PAID", 1);
            // 낙찰자 결제의 좌석 번호는 검증된 적이 없어 신뢰하지 않는다.
            sale(jdbc, "WINNER", "SEAT-7", "CONFIRMED", "PAID", 1);
            jdbc.update("update toss_payment_intents set marketplace_checkout_type='RAFFLE_WINNER' where intent_id='INTENT-WINNER'");
            // 주문이 두 건 연결된 선점이 있어도 확인 목록이 중복되지 않는다.
            order(jdbc, "SECOND-COPY", "SECOND", "PAID", 3);
        } finally {
            dataSource.destroy();
        }

        migrateTo("52");

        SingleConnectionDataSource verification = new SingleConnectionDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        try {
            JdbcTemplate after = new JdbcTemplate(verification);
            assertSeat(after, "SOLD", "SEAT-1", "SEAT-1");
            assertSeat(after, "PENDING", "SEAT-2", "SEAT-2");
            assertSeat(after, "RELEASED", null, null);
            assertSeat(after, "GOODS", null, null);
            assertSeat(after, "FIRST", "SEAT-4", "SEAT-4");
            // 첫 구매자를 환불해도 두 번째 구매자가 남아 있는 동안 좌석이 다시 팔리지 않는다.
            assertSeat(after, "SECOND", "SEAT-4", null);
            assertSeat(after, "REFUNDED", "SEAT-5", null);
            assertSeat(after, "REBOUGHT", "SEAT-5", "SEAT-5");
            assertSeat(after, "OWNER", "SEAT-6", "SEAT-6");
            assertSeat(after, "UNPAID", null, null);
            assertSeat(after, "IDLE", null, null);
            assertSeat(after, "PAYING-A", "SEAT-8", "SEAT-8");
            assertSeat(after, "PAYING-B", "SEAT-8", null);
            assertSeat(after, "IDLE-OLD", null, null);
            assertSeat(after, "OLD-PAYING-A", "SEAT-10", "SEAT-10");
            assertSeat(after, "OLD-PAYING-B", "SEAT-10", null);
            assertSeat(after, "UNREFUNDED", "SEAT-11", null);
            assertSeat(after, "VALID", "SEAT-11", "SEAT-11");
            assertSeat(after, "REFUNDED-ONLY", "SEAT-12", "SEAT-12");
            assertSeat(after, "WAITING", null, null);
            assertSeat(after, "SEATED", "SEAT-9", "SEAT-9");
            assertSeat(after, "LATE", "SEAT-9", null);
            assertSeat(after, "WINNER", null, null);

            List<Map<String, Object>> issues = after.queryForList(
                    "select reservation_id, status, failure_reason from inventory_sync_issues"
                            + " where issue_type = 'SEAT_CONFLICT_REVIEW_REQUIRED' order by reservation_id");
            assertEquals(List.of("RES-LATE", "RES-OLD-PAYING-B", "RES-PAYING-B", "RES-SECOND", "RES-UNREFUNDED"),
                    issues.stream().map(issue -> issue.get("reservation_id")).toList());
            // PENDING이면 자동 재고 보정이 처리하려 든다. 사람이 볼 목록에 바로 올린다.
            assertTrue(issues.stream().allMatch(issue -> "FAILED".equals(issue.get("status"))));
            assertTrue(String.valueOf(issues.get(1).get("failure_reason")).contains("payment=PAY-OLD-PAYING-B"));
            assertTrue(String.valueOf(issues.get(3).get("failure_reason")).contains("RES-FIRST"));

            after.execute("set session_replication_role = replica");
            assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> after.update(
                    "update inventory_reservations set active_seat_id = 'SEAT-1' where reservation_id = 'RES-GOODS'"));
        } finally {
            verification.destroy();
        }
    }

    private void migrateTo(String version) {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target(version).load().migrate();
    }

    private void sale(JdbcTemplate jdbc, String name, String seat, String status, String orderStatus, int minute) {
        jdbc.update("""
                insert into inventory_reservations (reservation_id, product_id, customer_id, quantity, status, origin,
                    source_type, source_id, claimed_intent_id, expires_at, created_at)
                values (?, 'TICKET', ?, 1, ?, 'DIRECT_INTENT', 'TOSS_INTENT', ?, ?, now(), timestamp '2026-12-01' + ? * interval '1 minute')
                """, "RES-" + name, "CUST-" + name, status, "INTENT-" + name, "INTENT-" + name, minute);
        jdbc.update("""
                insert into toss_payment_intents (intent_id, order_id, idempotency_key, request_hash, customer_id, product_id,
                    quantity, amount, currency, payment_method, order_name, customer_key, seat_id, marketplace_checkout_type,
                    status, success_url, fail_url, expires_at, created_at)
                values (?, ?, ?, 'hash', ?, 'TICKET', 1, 1000, 'KRW', 'CREDIT_CARD', 'ticket', 'key', ?, 'DIRECT',
                    'SUCCESS', 'http://localhost', 'http://localhost', now(), now())
                """, "INTENT-" + name, "ORD-" + name, "KEY-" + name, "CUST-" + name, seat);
        if (orderStatus != null) order(jdbc, name, name, orderStatus, minute);
    }

    private void payment(JdbcTemplate jdbc, String reservation, String status) {
        jdbc.update("insert into payments (payment_id, order_id, reservation_id, customer_id, amount, currency, method, status, created_at)"
                        + " values (?, ?, ?, ?, 1000, 'KRW', 'CREDIT_CARD', ?, now())",
                "PAY-" + reservation, "ORD-" + reservation, "RES-" + reservation, "CUST-" + reservation, status);
    }

    private void order(JdbcTemplate jdbc, String orderName, String reservation, String status, int minute) {
        jdbc.update("""
                insert into marketplace_orders (marketplace_order_id, sale_event_id, listing_id, seller_id, customer_id,
                    sale_type, checkout_type, status, fulfillment_status, product_id, quantity, amount, currency,
                    reservation_id, created_at)
                values (?, 'EVT', 'LIST', 'SELLER', ?, 'DROP', 'DIRECT', ?, 'DELIVERED', 'TICKET', 1, 1000, 'KRW', ?,
                    timestamp '2026-12-01' + ? * interval '1 minute')
                """, "MORD-" + orderName, "CUST-" + reservation, status, "RES-" + reservation, minute);
    }

    private void assertSeat(JdbcTemplate jdbc, String name, String seat, String activeSeat) {
        Map<String, Object> row = jdbc.queryForMap(
                "select seat_id, active_seat_id from inventory_reservations where reservation_id = ?", "RES-" + name);
        assertEquals(seat, row.get("seat_id"), name);
        if (activeSeat == null) assertNull(row.get("active_seat_id"), name);
        else assertEquals(activeSeat, row.get("active_seat_id"), name);
    }
}
