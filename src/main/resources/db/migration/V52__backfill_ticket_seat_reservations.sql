-- V44부터 바로 구매 선점(DIRECT_INTENT)이 좌석 번호 없이 저장돼, 결제가 끝난 좌석이 다시 판매됐다.
-- 결제 의도에 남은 좌석 번호로 활성 선점을 채운다. 추첨·경매 결제 의도의 seat_id는 검증된 적이 없어 쓰지 않는다.

-- 채우는 동안 선점이 취소되면, 취소된 행이 좌석을 계속 잡게 된다. 읽기는 막지 않는다.
LOCK TABLE inventory_reservations IN SHARE ROW EXCLUSIVE MODE;

-- 통계가 낡으면 선점마다 주문 전체를 다시 훑는 계획이 선택돼 배포가 길어진다.
ANALYZE inventory_reservations;
ANALYZE toss_payment_intents;
ANALYZE marketplace_orders;

CREATE TEMPORARY TABLE ticket_seat_claims ON COMMIT DROP AS
WITH orders_by_reservation AS (
    SELECT DISTINCT ON (reservation_id)
           reservation_id,
           marketplace_order_id,
           status IN ('REFUNDED', 'CANCELLED') AS closed
    FROM marketplace_orders
    WHERE reservation_id IS NOT NULL
    ORDER BY reservation_id, status IN ('REFUNDED', 'CANCELLED'), created_at
), claims AS (
    SELECT r.reservation_id,
           r.product_id,
           r.customer_id,
           r.quantity,
           r.status,
           r.payment_id,
           r.created_at,
           i.seat_id,
           o.marketplace_order_id,
           COALESCE(o.closed, FALSE) AS closed_order,
           -- 결제가 시작된 선점은 승인이 확정될 때까지 RESERVED로 남는다.
           r.status = 'CONFIRMED' OR r.authorization_state = 'STARTED' OR r.payment_id IS NOT NULL AS charged
    FROM inventory_reservations r
    JOIN toss_payment_intents i ON i.intent_id = r.claimed_intent_id
    LEFT JOIN orders_by_reservation o ON o.reservation_id = r.reservation_id
    WHERE r.origin = 'DIRECT_INTENT'
      AND r.status IN ('RESERVED', 'CONFIRMED')
      AND r.seat_id IS NULL
      AND i.marketplace_checkout_type = 'DIRECT'
      AND TRIM(COALESCE(i.seat_id, '')) <> ''
)
SELECT c.*,
       EXISTS (SELECT 1 FROM inventory_reservations a WHERE a.active_seat_id = c.seat_id) AS seat_taken,
       ROW_NUMBER() OVER (
           PARTITION BY c.seat_id
           ORDER BY c.closed_order,
                    CASE WHEN c.status = 'CONFIRMED' THEN 0 WHEN c.charged THEN 1 ELSE 2 END,
                    c.created_at,
                    c.reservation_id
       ) AS claim_order
FROM claims c;

ANALYZE ticket_seat_claims;

UPDATE inventory_reservations r
   SET seat_id = c.seat_id,
       active_seat_id = c.seat_id
  FROM ticket_seat_claims c
 WHERE c.reservation_id = r.reservation_id
   AND c.claim_order = 1
   AND NOT c.seat_taken;

-- 이미 중복 판매된 좌석. 유일 인덱스에는 한 건만 들어가지만, 결제했거나 결제 중인 나머지 건에도 seat_id를 남겨
-- 한쪽이 취소돼도 좌석이 다시 풀리지 않게 한다. 환불된 티켓도 좌석을 돌려놓지 않는 기존 정책을 따른다.
-- 아직 결제하지 않은 건은 비워 둔다. 결제 직전에 좌석을 확보하지 못하면 취소된다.
UPDATE inventory_reservations r
   SET seat_id = c.seat_id
  FROM ticket_seat_claims c
 WHERE c.reservation_id = r.reservation_id
   AND r.seat_id IS NULL
   AND c.charged;

ALTER TABLE inventory_sync_issues DROP CONSTRAINT IF EXISTS chk_inventory_sync_issue_type;
ALTER TABLE inventory_sync_issues ADD CONSTRAINT chk_inventory_sync_issue_type CHECK (issue_type IN (
    'RESERVE_RELEASE_REQUIRED', 'CONFIRM_DB_APPLY_REQUIRED', 'RELEASE_DB_APPLY_REQUIRED',
    'ORDER_CANCELLATION_RESTORE_REQUIRED', 'ROLLBACK_RELEASE_REQUIRED',
    'RELEASE_REDIS_REQUIRED', 'RESTORE_REDIS_REQUIRED', 'SEAT_CONFLICT_REVIEW_REQUIRED'
));

-- 어느 구매자를 환불할지는 사람이 정해야 하므로 자동 처리하지 않고 운영자 확인 목록(FAILED)에 올린다.
INSERT INTO inventory_sync_issues (
    issue_id, reservation_id, product_id, quantity, issue_type, status, failure_reason,
    attempt_count, created_at, updated_at
)
SELECT 'SEAT-CONFLICT-' || MD5(c.reservation_id),
       c.reservation_id,
       c.product_id,
       c.quantity,
       'SEAT_CONFLICT_REVIEW_REQUIRED',
       'FAILED',
       'Seat ' || c.seat_id || ' is also held by reservation ' || w.reservation_id
           || '. This reservation: status=' || c.status || ', customer=' || c.customer_id
           || ', payment=' || COALESCE(c.payment_id, 'none')
           || ', order=' || COALESCE(c.marketplace_order_id, 'none'),
       0,
       CURRENT_TIMESTAMP,
       CURRENT_TIMESTAMP
FROM ticket_seat_claims c
JOIN inventory_reservations w ON w.active_seat_id = c.seat_id AND w.reservation_id <> c.reservation_id
WHERE c.charged
  AND NOT c.closed_order;
