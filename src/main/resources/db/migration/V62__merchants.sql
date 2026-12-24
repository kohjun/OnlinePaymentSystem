-- 한 배포에서 예약을 받는 다른 사업자 (docs/api/v1/design.md의 "여러 사업자").
-- 마켓을 운영하는 고객사(app.tenancy.allowed-tenant-id)는 여기 적지 않는다.
CREATE TABLE IF NOT EXISTS merchants (
    tenant_id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    status VARCHAR(10) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT chk_merchants_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);
