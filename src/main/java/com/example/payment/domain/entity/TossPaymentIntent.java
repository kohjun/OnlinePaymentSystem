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
import lombok.ToString;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "toss_payment_intents")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TossPaymentIntent {

    public static final String WAITING_FOR_DEPOSIT = "WAITING_FOR_DEPOSIT";

    /** 아직 결과가 정해지지 않은 결제. 구매 한도, 중복 결제, 좌석 해제, 판매 중지를 판단할 때 함께 센다. */
    public static final java.util.Set<String> ACTIVE_STATUSES =
            java.util.Set.of("READY", "AUTHENTICATED", WAITING_FOR_DEPOSIT, "PENDING", "UNKNOWN");


    @Id
    @Column(name = "intent_id")
    private String intentId;

    @Column(name = "order_id", nullable = false)
    private String orderId;

    @Column(name = "idempotency_key", nullable = false)
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false)
    private String requestHash;

    @Column(name = "customer_id", nullable = false)
    private String customerId;

    @Column(name = "product_id", nullable = false)
    private String productId;

    @Column(nullable = false)
    private Integer quantity;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false)
    private String currency;

    @Column(name = "payment_method", nullable = false)
    private String paymentMethod;

    @Column(name = "order_name", nullable = false)
    private String orderName;

    @Column(name = "customer_key", nullable = false)
    private String customerKey;

    @Column(name = "merchant_id")
    private String merchantId;

    @Column(name = "client_id")
    private String clientId;

    @Column(name = "seat_id")
    private String seatId;

    @Column(name = "sale_event_id")
    private String saleEventId;

    @Column(name = "listing_id")
    private String listingId;

    @Column(name = "marketplace_checkout_type")
    private String marketplaceCheckoutType;

    @Column(name = "marketplace_source_id")
    private String marketplaceSourceId;

    @Column(name = "inventory_reservation_id")
    private String inventoryReservationId;

    @Column(name = "shipping_address_id")
    private String shippingAddressId;

    @Column(name = "shipping_recipient_name")
    private String shippingRecipientName;

    @Column(name = "shipping_contact_phone")
    private String shippingContactPhone;

    @Column(name = "shipping_postal_code")
    private String shippingPostalCode;

    @Column(name = "shipping_address", length = 1000)
    private String shippingAddress;

    @Column(name = "shipping_method")
    private String shippingMethod;

    @Column(name = "shipping_memo", length = 1000)
    private String shippingMemo;

    @Column(nullable = false)
    private String status;

    @Column(name = "payment_key")
    private String paymentKey;

    @Column(name = "workflow_id")
    private String workflowId;

    @Column(name = "response_body", columnDefinition = "TEXT")
    private String responseBody;

    @Column(name = "success_url", columnDefinition = "TEXT")
    private String successUrl;

    @Column(name = "fail_url", columnDefinition = "TEXT")
    private String failUrl;

    @Column(name = "virtual_account_bank", length = 60)
    private String virtualAccountBank;

    @Column(name = "virtual_account_number", length = 100)
    private String virtualAccountNumber;

    @Column(name = "virtual_account_due_date")
    private LocalDateTime virtualAccountDueDate;

    @Column(name = "depositor_name", length = 120)
    private String depositorName;

    @Column(name = "refund_bank_code", length = 3)
    private String refundBankCode;

    @ToString.Exclude
    @Column(name = "refund_account_encrypted", length = 500)
    private String refundAccountEncrypted;

    @Column(name = "refund_account_last4", length = 4)
    private String refundAccountLast4;

    @ToString.Exclude
    @Column(name = "refund_holder_name", length = 60)
    private String refundHolderName;

    @Column(name = "refund_account_version", nullable = false)
    private int refundAccountVersion;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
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
