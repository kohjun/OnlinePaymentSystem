package com.example.payment.domain.model.booking;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/** 확정된 예약의 취소 요청 하나. 예약 행을 잠근 채로만 바꾼다. */
@Entity
@Table(name = "booking_cancellations")
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BookingCancellation {

    @Id
    @Column(name = "cancellation_id")
    private String cancellationId;

    @Column(name = "booking_id", nullable = false, updatable = false)
    private String bookingId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private CancellationStatus status;

    @Column(name = "refund_amount", nullable = false)
    private Long refundAmount;

    @Column(updatable = false)
    private String reason;

    @Column(name = "rejection_reason")
    private String rejectionReason;

    /** 요청한 API 키. API 밖에서 환불해 생긴 취소에는 없다. */
    @Column(name = "requested_by", updatable = false)
    private String requestedBy;

    /** 승인하거나 거절한 API 키 */
    @Column(name = "decided_by")
    private String decidedBy;

    /** 관리자 화면에서 승인하거나 거절한 사람. 결정한 키가 있으면 없다. */
    @Column(name = "decided_by_user")
    private String decidedByUser;

    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** 환불 결과를 마지막으로 확인한 시각 */
    @Column(name = "checked_at", nullable = false)
    private Instant checkedAt;

    /** 같은 취소는 여러 번 처리해도 환불이 한 번만 요청된다. */
    public String refundKey() {
        return "booking-cancel-" + cancellationId;
    }

    void approve(String apiKeyId, String userId, Instant now) {
        decide(CancellationStatus.PROCESSING, apiKeyId, userId, now);
    }

    void reject(String apiKeyId, String userId, String reason, Instant now) {
        rejectionReason = reason;
        decide(CancellationStatus.REJECTED, apiKeyId, userId, now);
    }

    void complete(long refunded, Instant now) {
        refundAmount = refunded;
        completedAt = now;
        checkedAt = now;
        status = CancellationStatus.COMPLETED;
    }

    void fail(Instant now) {
        checkedAt = now;
        status = CancellationStatus.FAILED;
    }

    /** 환불 결과를 아직 모른다. */
    public void checked(Instant now) {
        checkedAt = now;
    }

    private void decide(CancellationStatus decision, String apiKeyId, String userId, Instant now) {
        decidedBy = apiKeyId;
        decidedByUser = userId;
        decidedAt = now;
        checkedAt = now;
        status = decision;
    }
}
