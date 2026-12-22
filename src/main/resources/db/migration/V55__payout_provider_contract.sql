-- 지급대행 공급자 계약: 거절된 송금의 재송금 기록, 계좌마다 새로 발급하는 refSellerId, 원 단위로 맞지 않는 정산액 정리.

-- 재송금은 새 행으로 남긴다. 이전 행은 지우지 않고 대체 시각을 기록해 늦게 도착한 결과를 계속 대조한다.
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS destination_seller_id VARCHAR(100);
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS superseded_at TIMESTAMP;
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS resent_by VARCHAR(100);
ALTER TABLE seller_payout_transfers ADD COLUMN IF NOT EXISTS resend_note VARCHAR(2000);

ALTER TABLE seller_payout_transfers DROP CONSTRAINT IF EXISTS chk_seller_payout_transfers_superseded;
ALTER TABLE seller_payout_transfers ADD CONSTRAINT chk_seller_payout_transfers_superseded
    CHECK (superseded_at IS NULL OR (resent_by IS NOT NULL AND resend_note IS NOT NULL));

-- 정산 한 건에 진행 중인 송금은 하나뿐이다.
CREATE UNIQUE INDEX IF NOT EXISTS ux_seller_payout_transfers_current
    ON seller_payout_transfers (payout_id)
    WHERE superseded_at IS NULL;

-- 토스는 한 번 쓴 refSellerId를 삭제 뒤에도 다시 받지 않는다. 계좌를 제출할 때마다 새로 발급하고,
-- 등록 응답을 잃어도 같은 값으로 다시 시도할 수 있게 등록 전에 저장한다.
ALTER TABLE seller_payout_accounts ADD COLUMN IF NOT EXISTS ref_seller_id VARCHAR(20);

UPDATE seller_payout_accounts
SET ref_seller_id = 'ES' || UPPER(SUBSTR(MD5(payout_account_id || ':' || RANDOM()::TEXT || ':' || CLOCK_TIMESTAMP()::TEXT), 1, 18))
WHERE ref_seller_id IS NULL
  AND (provider_seller_id IS NULL OR provider_seller_id = '');

CREATE UNIQUE INDEX IF NOT EXISTS ux_seller_payout_accounts_ref_seller
    ON seller_payout_accounts (ref_seller_id);

-- 원 단위 반올림을 적용하기 전에 만든 정산액. 현재 수수료 정책과 같이 수수료를 원 단위로 반올림하고
-- 나머지를 정산액으로 둔다. 송금 기록이 있거나 이미 끝난 건은 보낸 금액의 증빙이므로 바꾸지 않는다.
WITH rounded AS (
    SELECT p.payout_id,
           p.gross_amount AS gross,
           LEAST(ROUND(p.pg_fee, 0), p.gross_amount) AS pg_fee,
           ROUND(p.platform_fee, 0) AS platform_fee,
           ROUND(p.fee_vat, 0) AS fee_vat
    FROM seller_payouts p
    WHERE p.status IN ('HELD', 'READY_FOR_RELEASE', 'DISPUTED')
      AND p.net_amount <> TRUNC(p.net_amount)
      AND p.gross_amount = TRUNC(p.gross_amount)
      AND NOT EXISTS (SELECT 1 FROM seller_payout_transfers t WHERE t.payout_id = p.payout_id)
), capped AS (
    SELECT payout_id, gross, pg_fee,
           LEAST(platform_fee, gross - pg_fee) AS platform_fee,
           fee_vat
    FROM rounded
), settled AS (
    SELECT payout_id, gross, pg_fee, platform_fee,
           LEAST(fee_vat, gross - pg_fee - platform_fee) AS fee_vat
    FROM capped
)
UPDATE seller_payouts p
SET pg_fee = s.pg_fee,
    platform_fee = s.platform_fee,
    fee_vat = s.fee_vat,
    net_amount = s.gross - s.pg_fee - s.platform_fee - s.fee_vat
FROM settled s
WHERE p.payout_id = s.payout_id;
