-- 가상계좌는 발급 뒤 몇 시간에서 며칠 동안 입금을 기다린다. 그동안 바뀐 사실을 결제 행에 남긴다.
--   deposit_close_reason : 이 계좌로 입금을 더 받지 않기로 한 이유. 값이 있으면 토스에 취소를 요청한다.
--   deposit_reversed_at  : 토스가 입금 완료(DONE)를 다시 입금 대기로 되돌린 시각. 다시 입금되면 비운다.
--   deposit_recheck_at   : 워크플로가 끝난 결제를 토스에 다시 조회할 시각.
ALTER TABLE payments ADD COLUMN deposit_close_reason VARCHAR(40);
ALTER TABLE payments ADD COLUMN deposit_reversed_at TIMESTAMP;
ALTER TABLE payments ADD COLUMN deposit_recheck_at TIMESTAMP;
ALTER TABLE payments ADD CONSTRAINT chk_payments_deposit_close_reason CHECK (deposit_close_reason IS NULL OR deposit_close_reason IN (
    'METHOD_MISMATCH', 'DUE_DATE_UNKNOWN', 'DUE_DATE_TOO_LONG', 'BUYER_CANCELLED', 'EXPIRED', 'REVERSED', 'LATE_DEPOSIT'
));
CREATE INDEX idx_payments_deposit_recheck ON payments(deposit_recheck_at) WHERE deposit_recheck_at IS NOT NULL;

-- 입금된 가상계좌는 구매자의 환불 계좌 없이는 취소할 수 없다. 계좌번호는 암호문만 저장한다.
ALTER TABLE toss_payment_intents ADD COLUMN refund_bank_code VARCHAR(3);
ALTER TABLE toss_payment_intents ADD COLUMN refund_account_encrypted VARCHAR(500);
ALTER TABLE toss_payment_intents ADD COLUMN refund_account_last4 VARCHAR(4);
ALTER TABLE toss_payment_intents ADD COLUMN refund_holder_name VARCHAR(60);
-- 구매자가 계좌를 고칠 때마다 1씩 오른다. 거절된 환불은 이 값이 바뀌었을 때만 다시 보낸다.
ALTER TABLE toss_payment_intents ADD COLUMN refund_account_version INTEGER NOT NULL DEFAULT 0;
ALTER TABLE refunds ADD COLUMN refund_account_version INTEGER NOT NULL DEFAULT 0;
