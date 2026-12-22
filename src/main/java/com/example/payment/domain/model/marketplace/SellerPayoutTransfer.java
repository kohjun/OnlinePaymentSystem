package com.example.payment.domain.model.marketplace;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "seller_payout_transfers")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SellerPayoutTransfer {

    @Id
    @Column(name = "transfer_id", nullable = false, length = 64)
    private String transferId;

    @Column(name = "payout_id", nullable = false, length = 64)
    private String payoutId;

    @Column(name = "idempotency_key", nullable = false, length = 200)
    private String idempotencyKey;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private PayoutTransferStatus status;

    @Column(nullable = false, length = 100)
    private String provider;

    @Column(name = "provider_transfer_id", length = 255)
    private String providerTransferId;

    @Column(name = "attempt_count", nullable = false)
    private Integer attemptCount;

    @Column(name = "failure_reason", length = 1000)
    private String failureReason;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "schedule_type", nullable = false, length = 20)
    private PayoutScheduleType scheduleType = PayoutScheduleType.SCHEDULED;

    @Column(name = "payout_date")
    private java.time.LocalDate payoutDate;

    @Column(name = "transaction_description", length = 100)
    private String transactionDescription;

    @Column(name = "provider_status", length = 40)
    private String providerStatus;

    @Column(name = "last_checked_at")
    private LocalDateTime lastCheckedAt;

    @Column(name = "raw_receipt_ref", length = 500)
    private String rawReceiptRef;

    /** 송금을 요청할 때 목적지로 보낸 제공자 셀러 ID. 나중에 계좌가 바뀌어도 그대로 남긴다. */
    @Column(name = "destination_seller_id", length = 100)
    private String destinationSellerId;

    /** 거절된 뒤 새 송금으로 대체된 시각. 비어 있는 행이 정산 건의 현재 송금이다. */
    @Column(name = "superseded_at")
    private LocalDateTime supersededAt;

    @Column(name = "resent_by", length = 100)
    private String resentBy;

    @Column(name = "resend_note", length = 2000)
    private String resendNote;

    /** 제공자의 기간 조회에서 이 송금을 찾을 기준일. 지급일을 저장하기 전에 만든 송금은 생성일을 쓴다. */
    public java.time.LocalDate lookupDate() {
        if (payoutDate != null) {
            return payoutDate;
        }
        return createdAt != null ? createdAt.toLocalDate() : null;
    }

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
        if (attemptCount == null) {
            attemptCount = 0;
        }
        if (status == null) {
            status = PayoutTransferStatus.CREATED;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
