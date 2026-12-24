package com.example.payment.domain.repository;

import com.example.payment.domain.entity.RefundRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Optional;

@Repository
public interface RefundRecordRepository extends JpaRepository<RefundRecord, String> {
    java.util.List<RefundRecord> findByPaymentIdAndStatusInOrderByCreatedAtAsc(String paymentId, java.util.Collection<String> statuses);

    /**
     * 결제사에서 결과를 다시 확인할 환불. 거절된 예약 취소를 다시 요청하면 새 환불이 생기므로 이전 환불은 뺀다. 이전 환불까지
     * 확인하면 새 환불의 성공이 거절된 환불에도 적혀 두 번 환불한 것처럼 남는다.
     */
    String TO_RECHECK = """
            SELECT r FROM RefundRecord r
            WHERE r.status IN ('PROCESSING', 'UNKNOWN', 'FAILED')
              AND NOT (r.status = 'FAILED' AND r.idempotencyKey LIKE 'booking-cancel-%'
                       AND EXISTS (SELECT 1 FROM RefundRecord later
                                   WHERE later.paymentId = r.paymentId AND later.createdAt > r.createdAt))
            """;

    /** 확인한 지 오래된 순이다. */
    @Query(TO_RECHECK + " ORDER BY r.updatedAt")
    java.util.List<RefundRecord> findToRecheck(org.springframework.data.domain.Pageable pageable);

    @Query(TO_RECHECK + " AND r.paymentId = :paymentId ORDER BY r.createdAt")
    java.util.List<RefundRecord> findToRecheck(@Param("paymentId") String paymentId);

    Optional<RefundRecord> findByPaymentIdAndIdempotencyKey(String paymentId, String idempotencyKey);

    @Query("SELECT COALESCE(SUM(r.amount), 0) FROM RefundRecord r WHERE r.paymentId = :paymentId AND r.status = 'SUCCEEDED'")
    BigDecimal sumSucceededAmountByPaymentId(@Param("paymentId") String paymentId);
}
