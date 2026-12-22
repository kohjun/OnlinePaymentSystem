-- 만료된 낙찰 예약의 수량을 다음 순위 예약으로 옮긴 뒤 Redis에 반영할 작업.
-- reservation_id는 새 예약, replaced_reservation_id는 수량을 넘겨준 예약이다.
ALTER TABLE inventory_sync_issues ADD COLUMN replaced_reservation_id VARCHAR(100);

ALTER TABLE inventory_sync_issues DROP CONSTRAINT IF EXISTS chk_inventory_sync_issue_type;
ALTER TABLE inventory_sync_issues ADD CONSTRAINT chk_inventory_sync_issue_type CHECK (issue_type IN (
    'RESERVE_RELEASE_REQUIRED', 'CONFIRM_DB_APPLY_REQUIRED', 'RELEASE_DB_APPLY_REQUIRED',
    'ORDER_CANCELLATION_RESTORE_REQUIRED', 'ROLLBACK_RELEASE_REQUIRED',
    'RELEASE_REDIS_REQUIRED', 'RESTORE_REDIS_REQUIRED', 'SEAT_CONFLICT_REVIEW_REQUIRED',
    'HAND_OVER_REDIS_REQUIRED'
));
ALTER TABLE inventory_sync_issues ADD CONSTRAINT chk_inventory_sync_issue_replaced CHECK (
    issue_type <> 'HAND_OVER_REDIS_REQUIRED' OR replaced_reservation_id IS NOT NULL
);
