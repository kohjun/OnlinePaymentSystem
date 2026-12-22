package com.example.payment.presentation.dto.response;

import com.example.payment.domain.model.marketplace.FulfillmentStatus;
import com.example.payment.domain.model.marketplace.DisputeResolution;
import com.example.payment.domain.model.marketplace.MarketplaceCheckoutType;
import com.example.payment.domain.model.marketplace.MarketplaceOrderStatus;
import com.example.payment.domain.model.marketplace.SaleType;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Builder
public class MarketplaceOrderResponse {

    private String marketplaceOrderId;
    private String cancellationStatus;
    /** 구매자가 환불 계좌를 다시 입력해야 환불이 이어진다. */
    private boolean refundAccountRequired;
    /** 입금이 취소돼 다시 입금되기를 기다리는 주문. 그동안 발송과 정산이 막힌다. */
    private boolean depositReversed;
    private String saleEventId;
    private String listingId;
    private String sellerId;
    private String customerId;
    private SaleType saleType;
    private MarketplaceCheckoutType checkoutType;
    private MarketplaceOrderStatus status;
    private FulfillmentStatus fulfillmentStatus;
    private String productId;
    private Integer quantity;
    private BigDecimal amount;
    private String currency;
    private String reservationId;
    private String orderId;
    private String paymentId;
    private String paymentMethod;
    private String workflowId;
    private String sourceId;
    private String seatId;
    private String shippingAddressId;
    private String shippingRecipientName;
    private String shippingContactPhone;
    private String shippingPostalCode;
    private String shippingAddress;
    private String shippingMethod;
    private String shippingMemo;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime createdAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime paidAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime updatedAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime fulfilledAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime shippedAt;

    private String trackingCarrier;
    private String trackingNumber;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime buyerConfirmedAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime autoConfirmAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime disputedAt;

    private String disputeReason;
    private DisputeResolution disputeResolution;
    private String disputeResolutionNote;
    private String disputeResolvedBy;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss['Z']")
    private LocalDateTime disputeResolvedAt;
}
