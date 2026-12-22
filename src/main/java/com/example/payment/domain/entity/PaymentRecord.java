package com.example.payment.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
@Table(name = "payments")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PaymentRecord {

    @Id
    private String paymentId;

    @Column(nullable = false)
    private String orderId;

    @Column(nullable = false)
    private String reservationId;

    @Column(nullable = false)
    private String customerId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false)
    private String currency;

    @Column(nullable = false)
    private String method;

    @Column(nullable = false)
    private String status;

    private String transactionId;
    private String approvalNumber;
    private String gatewayName;

    @Column(columnDefinition = "TEXT")
    private String failureReason;

    @Column(name = "virtual_account_bank", length = 60)
    private String virtualAccountBank;

    @Column(name = "virtual_account_number", length = 100)
    private String virtualAccountNumber;

    @Column(name = "virtual_account_due_date")
    private LocalDateTime virtualAccountDueDate;

    /** 이 계좌로 입금을 더 받지 않기로 한 이유. {@link com.example.payment.application.service.VirtualAccountPolicy} 참고. */
    @Column(name = "deposit_close_reason", length = 40)
    private String depositCloseReason;

    /** 토스가 입금 완료를 입금 대기로 되돌린 시각. 다시 입금되면 비운다. */
    @Column(name = "deposit_reversed_at")
    private LocalDateTime depositReversedAt;

    /** 워크플로가 끝난 뒤 토스에 입금 상태를 다시 조회할 시각. */
    @Column(name = "deposit_recheck_at")
    private LocalDateTime depositRecheckAt;

    @Column(name = "pg_fee_amount", precision = 19, scale = 2)
    private BigDecimal pgFeeAmount;

    private LocalDateTime processedAt;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
