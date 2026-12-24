-- v1 API의 취소 요청, 승인, 환불 (docs/api/v1/design.md 4단계).

-- 마지막의 ALTER TABLE에 필요한 잠금을 먼저 얻는다. 아래 외래 키의 약한 잠금부터 잡으면 예약을 바꾸는 요청과 서로 기다릴 수 있다.
LOCK TABLE bookings IN ACCESS EXCLUSIVE MODE;

-- 취소 요청 하나가 한 행이다. 거절되거나 환불에 실패한 뒤 다시 요청하면 새 행을 만들어 누가 무엇을 결정했는지 남긴다.
CREATE TABLE IF NOT EXISTS booking_cancellations (
    cancellation_id VARCHAR(64) PRIMARY KEY,
    booking_id VARCHAR(30) NOT NULL,
    status VARCHAR(20) NOT NULL,
    refund_amount BIGINT NOT NULL,
    reason VARCHAR(200),
    rejection_reason VARCHAR(200),
    -- 요청하고 결정한 API 키. 결제사 화면 등 API 밖에서 환불했으면 비어 있다.
    requested_by VARCHAR(40),
    decided_by VARCHAR(40),
    requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
    decided_at TIMESTAMP WITH TIME ZONE,
    completed_at TIMESTAMP WITH TIME ZONE,
    -- 환불 결과를 마지막으로 확인한 시각. 오래 기다린 것부터 다시 확인한다.
    checked_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_booking_cancellations_booking FOREIGN KEY (booking_id) REFERENCES bookings (booking_id),
    CONSTRAINT fk_booking_cancellations_requester FOREIGN KEY (requested_by) REFERENCES api_keys (api_key_id),
    CONSTRAINT fk_booking_cancellations_decider FOREIGN KEY (decided_by) REFERENCES api_keys (api_key_id),
    CONSTRAINT chk_booking_cancellations_status CHECK (
        status IN ('AWAITING_APPROVAL', 'PROCESSING', 'COMPLETED', 'REJECTED', 'FAILED')),
    CONSTRAINT chk_booking_cancellations_refund CHECK (refund_amount >= 0),
    CONSTRAINT chk_booking_cancellations_completion CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL)),
    CONSTRAINT chk_booking_cancellations_rejection CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL)),
    -- 환불은 결정한 키가 있어야 시작한다. 코드가 잘못돼도 승인 없이 환불 중이 될 수 없다.
    CONSTRAINT chk_booking_cancellations_decision CHECK (
        status NOT IN ('PROCESSING', 'REJECTED', 'FAILED') OR decided_by IS NOT NULL)
);

-- 한 예약에서 진행 중이거나 끝난 취소는 하나뿐이다.
CREATE UNIQUE INDEX IF NOT EXISTS ux_booking_cancellations_live ON booking_cancellations (booking_id)
    WHERE status IN ('AWAITING_APPROVAL', 'PROCESSING', 'COMPLETED');
CREATE INDEX IF NOT EXISTS ix_booking_cancellations_status ON booking_cancellations (status, checked_at);

-- 가장 최근의 취소 요청
ALTER TABLE bookings ADD COLUMN IF NOT EXISTS cancellation_id VARCHAR(64)
    CONSTRAINT fk_bookings_cancellation REFERENCES booking_cancellations (cancellation_id);
CREATE UNIQUE INDEX IF NOT EXISTS ux_bookings_cancellation ON bookings (cancellation_id);
