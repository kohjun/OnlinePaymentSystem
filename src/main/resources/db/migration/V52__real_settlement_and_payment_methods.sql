-- Real settlement & payment method expansion (PG/Platform/VAT breakdown, Seller KYC / Toss v2 Sellers, Virtual Account, Statements)

ALTER TABLE sellers ADD COLUMN IF NOT EXISTS business_type VARCHAR(32) NOT NULL DEFAULT 'INDIVIDUAL';
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS legal_name VARCHAR(200);
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS business_registration_number VARCHAR(30);
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS contact_email VARCHAR(255);
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS contact_phone VARCHAR(40);
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS provider_seller_id VARCHAR(100);
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS provider_seller_status VARCHAR(40) NOT NULL DEFAULT 'UNREGISTERED';
ALTER TABLE sellers ADD COLUMN IF NOT EXISTS provider_seller_synced_at TIMESTAMP;

ALTER TABLE sellers DROP CONSTRAINT IF EXISTS chk_sellers_business_type;
ALTER TABLE sellers ADD CONSTRAINT chk_sellers_business_type
    CHECK (business_type IN ('INDIVIDUAL', 'INDIVIDUAL_BUSINESS', 'CORPORATE'));

ALTER TABLE sellers DROP CONSTRAINT IF EXISTS chk_sellers_provider_status;
ALTER TABLE sellers ADD CONSTRAINT chk_sellers_provider_status
    CHECK (provider_seller_status IN ('UNREGISTERED', 'APPROVAL_REQUIRED', 'PARTIALLY_APPROVED', 'KYC_REQUIRED', 'APPROVED', 'REJECTED'));

CREATE INDEX IF NOT EXISTS ix_sellers_provider_seller ON sellers(provider_seller_id);

ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS business_type VARCHAR(32) NOT NULL DEFAULT 'INDIVIDUAL';
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS account_number_ciphertext TEXT;
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS legal_name VARCHAR(200);
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS business_registration_number VARCHAR(30);
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS contact_email VARCHAR(255);
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS contact_phone VARCHAR(40);
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS provider_seller_id VARCHAR(100);
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS provider_seller_status VARCHAR(40) NOT NULL DEFAULT 'UNREGISTERED';

ALTER TABLE seller_payout_accounts DROP CONSTRAINT IF EXISTS chk_seller_payout_accounts_business_type;
ALTER TABLE seller_payout_accounts ADD CONSTRAINT chk_seller_payout_accounts_business_type
    CHECK (business_type IN ('INDIVIDUAL', 'INDIVIDUAL_BUSINESS', 'CORPORATE'));

ALTER TABLE seller_payout_accounts DROP CONSTRAINT IF EXISTS chk_seller_payout_accounts_provider_status;
ALTER TABLE seller_payout_accounts ADD CONSTRAINT chk_seller_payout_accounts_provider_status
    CHECK (provider_seller_status IN ('UNREGISTERED', 'APPROVAL_REQUIRED', 'PARTIALLY_APPROVED', 'KYC_REQUIRED', 'APPROVED', 'REJECTED'));

ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS payment_method VARCHAR(40);
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS pg_fee NUMERIC(19,2) NOT NULL DEFAULT 0;
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS pg_fee_rate NUMERIC(8,6) NOT NULL DEFAULT 0;
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS platform_fee_rate NUMERIC(8,6) NOT NULL DEFAULT 0.100000;
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS fee_vat NUMERIC(19,2) NOT NULL DEFAULT 0;
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS fee_policy_version VARCHAR(40) NOT NULL DEFAULT 'V2_2026_KR';
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS schedule_type VARCHAR(20) NOT NULL DEFAULT 'SCHEDULED';
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS scheduled_payout_date DATE;
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS statement_id VARCHAR(100);
ALTER TABLE seller_payouts ADD COLUMN IF NOT EXISTS auto_confirm_at TIMESTAMP;

ALTER TABLE seller_payouts DROP CONSTRAINT IF EXISTS chk_seller_payouts_pg_fee_non_negative;
ALTER TABLE seller_payouts ADD CONSTRAINT chk_seller_payouts_pg_fee_non_negative CHECK (pg_fee >= 0);

ALTER TABLE seller_payouts DROP CONSTRAINT IF EXISTS chk_seller_payouts_fee_vat_non_negative;
ALTER TABLE seller_payouts ADD CONSTRAINT chk_seller_payouts_fee_vat_non_negative CHECK (fee_vat >= 0);

ALTER TABLE seller_payouts DROP CONSTRAINT IF EXISTS chk_seller_payouts_schedule_type;
ALTER TABLE seller_payouts ADD CONSTRAINT chk_seller_payouts_schedule_type
    CHECK (schedule_type IN ('EXPRESS', 'SCHEDULED'));

CREATE INDEX IF NOT EXISTS ix_seller_payouts_status_schedule ON seller_payouts(status, scheduled_payout_date);
CREATE INDEX IF NOT EXISTS ix_seller_payouts_statement ON seller_payouts(statement_id);

ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS schedule_type VARCHAR(20) NOT NULL DEFAULT 'SCHEDULED';
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS payout_date DATE;
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS transaction_description VARCHAR(100);
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS provider_status VARCHAR(40);
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS last_checked_at TIMESTAMP;
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS raw_receipt_ref VARCHAR(500);

ALTER TABLE seller_payout_transfers DROP CONSTRAINT IF EXISTS chk_seller_payout_transfers_schedule_type;
ALTER TABLE seller_payout_transfers ADD CONSTRAINT chk_seller_payout_transfers_schedule_type
    CHECK (schedule_type IN ('EXPRESS', 'SCHEDULED'));

CREATE INDEX IF NOT EXISTS ix_seller_payout_transfers_status_checked ON seller_payout_transfers(status, last_checked_at);

CREATE TABLE IF NOT EXISTS settlement_statements (
    statement_id VARCHAR(100) PRIMARY KEY,
    seller_id VARCHAR(255) NOT NULL,
    period_start DATE NOT NULL,
    period_end DATE NOT NULL,
    payout_count INTEGER NOT NULL CHECK (payout_count >= 0),
    gross_amount NUMERIC(19,2) NOT NULL CHECK (gross_amount >= 0),
    pg_fee_amount NUMERIC(19,2) NOT NULL CHECK (pg_fee_amount >= 0),
    platform_fee_amount NUMERIC(19,2) NOT NULL CHECK (platform_fee_amount >= 0),
    fee_vat_amount NUMERIC(19,2) NOT NULL CHECK (fee_vat_amount >= 0),
    net_amount NUMERIC(19,2) NOT NULL CHECK (net_amount >= 0),
    currency VARCHAR(3) NOT NULL DEFAULT 'KRW',
    status VARCHAR(32) NOT NULL CHECK (status IN ('GENERATED', 'PAID', 'PARTIAL', 'FAILED')),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP,
    CONSTRAINT fk_settlement_statements_seller FOREIGN KEY (seller_id) REFERENCES sellers(seller_id)
);

CREATE INDEX IF NOT EXISTS ix_settlement_statements_seller_period ON settlement_statements(seller_id, period_end DESC);

ALTER TABLE toss_payment_intents DROP CONSTRAINT IF EXISTS chk_toss_payment_intents_status;
ALTER TABLE toss_payment_intents ADD CONSTRAINT chk_toss_payment_intents_status
    CHECK (status IN ('READY', 'AUTHENTICATED', 'WAITING_FOR_DEPOSIT', 'PENDING', 'SUCCESS', 'FAILED', 'CANCELLED', 'CANCELED', 'EXPIRED', 'UNKNOWN'));

ALTER TABLE toss_payment_intents ADD COLUMN IF NOT EXISTS virtual_account_bank VARCHAR(60);
ALTER TABLE toss_payment_intents ADD COLUMN IF NOT EXISTS virtual_account_number VARCHAR(100);
ALTER TABLE toss_payment_intents ADD COLUMN IF NOT EXISTS virtual_account_due_date TIMESTAMP;
ALTER TABLE toss_payment_intents ADD COLUMN IF NOT EXISTS depositor_name VARCHAR(120);

ALTER TABLE payments DROP CONSTRAINT IF EXISTS chk_payments_status;
ALTER TABLE payments ADD CONSTRAINT chk_payments_status
    CHECK (status IN (
        'CREATED', 'PROCESSING', 'WAITING_FOR_DEPOSIT', 'APPROVED', 'COMPLETED', 'FAILED', 'UNKNOWN',
        'REFUNDED', 'PARTIALLY_REFUNDED', 'REFUND_UNKNOWN', 'REFUND_FAILED',
        'CANCELLED', 'CANCELED'
    ));

ALTER TABLE payments ADD COLUMN IF NOT EXISTS virtual_account_bank VARCHAR(60);
ALTER TABLE payments ADD COLUMN IF NOT EXISTS virtual_account_number VARCHAR(100);
ALTER TABLE payments ADD COLUMN IF NOT EXISTS virtual_account_due_date TIMESTAMP;
ALTER TABLE payments ADD COLUMN IF NOT EXISTS pg_fee_amount NUMERIC(19,2);

ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS payment_method VARCHAR(40);
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS auto_confirm_at TIMESTAMP;
CREATE INDEX IF NOT EXISTS ix_marketplace_orders_auto_confirm ON marketplace_orders(status, fulfillment_status, auto_confirm_at);

ALTER TABLE toss_webhook_events ADD COLUMN IF NOT EXISTS resource_id VARCHAR(255);
