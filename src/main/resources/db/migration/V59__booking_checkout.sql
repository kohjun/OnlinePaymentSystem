-- v1 API의 결제 링크와 결제 페이지 (docs/api/v1/design.md 3단계).

ALTER TABLE bookings
    -- 결제 페이지 주소의 비밀값. 같은 링크를 다시 돌려줘야 하므로 그대로 보관한다.
    ADD COLUMN IF NOT EXISTS checkout_token VARCHAR(32),
    -- 무료 예약에는 결제가 없다.
    ADD COLUMN IF NOT EXISTS payment_intent_id VARCHAR(255),
    -- 결제 페이지에서 고객이 입력한 값
    ADD COLUMN IF NOT EXISTS customer_name VARCHAR(50),
    ADD COLUMN IF NOT EXISTS customer_phone VARCHAR(20);

CREATE UNIQUE INDEX IF NOT EXISTS ux_bookings_checkout_token ON bookings (checkout_token);

-- 결제 링크를 만든 예약도 기한이 지나면 자리를 반환한다.
DROP INDEX IF EXISTS ix_bookings_held_expiry;
CREATE INDEX IF NOT EXISTS ix_bookings_unpaid_expiry ON bookings (expires_at)
    WHERE status IN ('HELD', 'AWAITING_PAYMENT');
