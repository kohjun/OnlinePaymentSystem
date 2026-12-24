-- 관리자 화면에서 사람이 결정한 취소. API 키로 결정했으면 decided_by에, 사람이 결정했으면 여기에 남는다.
ALTER TABLE booking_cancellations ADD COLUMN IF NOT EXISTS decided_by_user VARCHAR(255);

-- 환불은 결정한 키나 사람이 하나 있어야 시작한다. 코드가 잘못돼도 승인 없이 환불 중이 될 수 없다.
ALTER TABLE booking_cancellations DROP CONSTRAINT IF EXISTS chk_booking_cancellations_decision;
ALTER TABLE booking_cancellations ADD CONSTRAINT chk_booking_cancellations_decision CHECK (
    status NOT IN ('PROCESSING', 'REJECTED', 'FAILED') OR (decided_by IS NULL) <> (decided_by_user IS NULL));
