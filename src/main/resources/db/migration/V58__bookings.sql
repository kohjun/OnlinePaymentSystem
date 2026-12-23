-- v1 API의 예약 선점 (docs/api/v1/design.md 2단계).

ALTER TABLE inventory_reservations DROP CONSTRAINT IF EXISTS chk_inventory_reservation_origin;
ALTER TABLE inventory_reservations ADD CONSTRAINT chk_inventory_reservation_origin
    CHECK (origin IN ('CHECKOUT', 'DIRECT_INTENT', 'RAFFLE_WINNER', 'AUCTION_WINNER', 'BOOKING'));

-- 예약 하나가 재고 선점 하나다. booking_id를 선점 번호로도 쓴다.
CREATE TABLE IF NOT EXISTS bookings (
    booking_id VARCHAR(30) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    api_key_id VARCHAR(40) NOT NULL,
    slot_id VARCHAR(64) NOT NULL,
    customer_reference VARCHAR(128) NOT NULL,
    quantity INTEGER NOT NULL,
    status VARCHAR(20) NOT NULL,
    -- 아래는 선점할 때의 값이다. 예약이 끝난 뒤 사업자가 시간을 바꿔도 이 예약이 무엇이었는지는 바뀌지 않는다.
    offering_id VARCHAR(64) NOT NULL,
    offering_title VARCHAR(100) NOT NULL,
    starts_at TIMESTAMP WITH TIME ZONE NOT NULL,
    ends_at TIMESTAMP WITH TIME ZONE NOT NULL,
    time_zone VARCHAR(64) NOT NULL,
    refundable_until TIMESTAMP WITH TIME ZONE,
    total_price BIGINT NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_bookings_hold FOREIGN KEY (booking_id) REFERENCES inventory_reservations (reservation_id),
    CONSTRAINT fk_bookings_api_key FOREIGN KEY (api_key_id) REFERENCES api_keys (api_key_id),
    CONSTRAINT fk_bookings_slot FOREIGN KEY (tenant_id, slot_id) REFERENCES bookable_slots (tenant_id, slot_id),
    CONSTRAINT chk_bookings_quantity CHECK (quantity > 0),
    CONSTRAINT chk_bookings_total_price CHECK (total_price >= 0),
    CONSTRAINT chk_bookings_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_bookings_status CHECK (status IN ('HELD', 'AWAITING_PAYMENT', 'PAYMENT_PROCESSING', 'CONFIRMED',
        'PAYMENT_FAILED', 'EXPIRED', 'RELEASED', 'CANCELLED'))
);

-- 같은 고객은 같은 시간에 진행 중인 예약을 하나만 갖는다.
CREATE UNIQUE INDEX IF NOT EXISTS ux_bookings_active_customer
    ON bookings (tenant_id, slot_id, customer_reference)
    WHERE status IN ('HELD', 'AWAITING_PAYMENT', 'PAYMENT_PROCESSING');
-- 기한이 지난 선점을 찾는다.
CREATE INDEX IF NOT EXISTS ix_bookings_held_expiry ON bookings (expires_at) WHERE status = 'HELD';
-- 목록은 최근에 만든 순으로 이어 읽는다.
CREATE INDEX IF NOT EXISTS ix_bookings_created ON bookings (tenant_id, created_at DESC, booking_id DESC);
CREATE INDEX IF NOT EXISTS ix_bookings_api_key ON bookings (api_key_id, created_at DESC, booking_id DESC);
CREATE INDEX IF NOT EXISTS ix_bookings_customer ON bookings (tenant_id, customer_reference, created_at DESC);
CREATE INDEX IF NOT EXISTS ix_bookings_slot ON bookings (tenant_id, slot_id, created_at DESC);

-- 예약과 같은 트랜잭션에 쓴다. 행이 있으면 예약도 반드시 있고, 실패한 요청의 키는 남지 않는다.
CREATE TABLE IF NOT EXISTS booking_idempotency_keys (
    tenant_id VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    booking_id VARCHAR(30) NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, idempotency_key),
    CONSTRAINT fk_booking_idempotency_keys_booking FOREIGN KEY (booking_id) REFERENCES bookings (booking_id)
);

CREATE INDEX IF NOT EXISTS ix_booking_idempotency_keys_expiry ON booking_idempotency_keys (expires_at);
