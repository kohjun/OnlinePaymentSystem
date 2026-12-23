-- v1 API의 키, 예약 상품, 예약 시간 (docs/api/v1/design.md 1단계).

-- 키 원문은 저장하지 않는다. 키는 256비트 난수라 해시만으로 찾아도 추측할 수 없다.
CREATE TABLE IF NOT EXISTS api_keys (
    api_key_id VARCHAR(40) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    name VARCHAR(100) NOT NULL,
    kind VARCHAR(10) NOT NULL,
    scopes VARCHAR(300) NOT NULL,
    key_hash VARCHAR(64) NOT NULL,
    key_hint VARCHAR(4) NOT NULL,
    created_by VARCHAR(255) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE,
    revoked_by VARCHAR(255),
    revoked_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT ux_api_keys_key_hash UNIQUE (key_hash),
    CONSTRAINT chk_api_keys_kind CHECK (kind IN ('SERVER', 'AGENT')),
    -- 에이전트 키로는 상품을 바꾸거나 환불을 승인할 수 없다. 발급 코드가 잘못돼도 여기서 막힌다.
    CONSTRAINT chk_api_keys_agent_scopes CHECK (
        kind <> 'AGENT' OR (scopes NOT LIKE '%catalog:write%' AND scopes NOT LIKE '%cancellations:approve%')),
    CONSTRAINT chk_api_keys_revocation CHECK ((revoked_at IS NULL) = (revoked_by IS NULL))
);

CREATE INDEX IF NOT EXISTS ix_api_keys_tenant_created ON api_keys (tenant_id, created_at DESC);

CREATE TABLE IF NOT EXISTS bookable_offerings (
    tenant_id VARCHAR(64) NOT NULL,
    offering_id VARCHAR(64) NOT NULL,
    title VARCHAR(100) NOT NULL,
    description VARCHAR(2000),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, offering_id)
);

-- 시간 하나가 재고 엔진의 상품 하나다. 가격은 products, 정원과 잔여 수량은 inventory에만 둔다.
CREATE TABLE IF NOT EXISTS bookable_slots (
    tenant_id VARCHAR(64) NOT NULL,
    slot_id VARCHAR(64) NOT NULL,
    offering_id VARCHAR(64) NOT NULL,
    product_id VARCHAR(255) NOT NULL,
    starts_at TIMESTAMP WITH TIME ZONE NOT NULL,
    ends_at TIMESTAMP WITH TIME ZONE NOT NULL,
    time_zone VARCHAR(64) NOT NULL,
    sales_status VARCHAR(10) NOT NULL,
    seating VARCHAR(10) NOT NULL,
    max_quantity_per_booking INTEGER NOT NULL,
    sales_end_at TIMESTAMP WITH TIME ZONE NOT NULL,
    refundable_until TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, slot_id),
    CONSTRAINT ux_bookable_slots_product UNIQUE (product_id),
    CONSTRAINT fk_bookable_slots_product FOREIGN KEY (product_id) REFERENCES products (id),
    -- 고객사까지 묶어 참조하므로 다른 고객사의 예약 상품에 시간을 붙일 수 없다.
    CONSTRAINT fk_bookable_slots_offering FOREIGN KEY (tenant_id, offering_id)
        REFERENCES bookable_offerings (tenant_id, offering_id),
    CONSTRAINT chk_bookable_slots_period CHECK (ends_at > starts_at),
    CONSTRAINT chk_bookable_slots_sales_status CHECK (sales_status IN ('OPEN', 'CLOSED')),
    CONSTRAINT chk_bookable_slots_seating CHECK (seating IN ('GENERAL', 'ASSIGNED')),
    CONSTRAINT chk_bookable_slots_max_quantity CHECK (max_quantity_per_booking BETWEEN 1 AND 100)
);

-- 조회는 시작 시각 순으로 이어 읽는다.
CREATE INDEX IF NOT EXISTS ix_bookable_slots_start ON bookable_slots (tenant_id, starts_at, slot_id);
CREATE INDEX IF NOT EXISTS ix_bookable_slots_offering ON bookable_slots (tenant_id, offering_id);
