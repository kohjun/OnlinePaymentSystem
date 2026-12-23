package com.example.payment.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(
        name = "refunds",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "ux_refunds_payment_idempotency",
                        columnNames = {"payment_id", "idempotency_key"}
                )
        }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RefundRecord {

    @Id
    @Column(name = "refund_id")
    private String refundId;

    @Column(name = "payment_id", nullable = false)
    private String paymentId;

    @Column(name = "idempotency_key", nullable = false)
    private String idempotencyKey;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false)
    private String status;

    @Column(name = "provider_refund_id")
    private String providerRefundId;
    private String sourceType;
    private String sourceId;
    @Column(name = "active_payment_id")
    private String activePaymentId;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    /** 이 시도가 사용한 환불 계좌의 버전. 계좌가 고쳐지지 않았으면 거절된 환불을 다시 보내지 않는다. */
    @Column(name = "refund_account_version", nullable = false)
    private int refundAccountVersion;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @PrePersist
    void onCreate() {
        updateActivePayment();
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updateActivePayment();
        updatedAt = LocalDateTime.now();
    }

    private void updateActivePayment() {
        activePaymentId = "PROCESSING".equals(status) || "UNKNOWN".equals(status) ? paymentId : null;
    }
}
