package com.example.payment.domain.model.booking;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 예약 하나. {@link #bookingId}는 재고 선점 번호로도 쓴다. 상품, 시각, 가격, 취소 기한은 선점할 때의 값으로 고정된다.
 */
@Entity
@Table(name = "bookings")
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Booking {

    @Id
    @Column(name = "booking_id")
    private String bookingId;

    @Column(name = "tenant_id", nullable = false, updatable = false)
    private String tenantId;

    /** 예약을 만든 키. AGENT 키는 자기가 만든 예약만 볼 수 있다. */
    @Column(name = "api_key_id", nullable = false, updatable = false)
    private String apiKeyId;

    @Column(name = "slot_id", nullable = false, updatable = false)
    private String slotId;

    @Column(name = "customer_reference", nullable = false, updatable = false)
    private String customerReference;

    @Column(nullable = false, updatable = false)
    private Integer quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingStatus status;

    @Column(name = "offering_id", nullable = false, updatable = false)
    private String offeringId;

    @Column(name = "offering_title", nullable = false, updatable = false)
    private String offeringTitle;

    @Column(name = "starts_at", nullable = false, updatable = false)
    private Instant startsAt;

    @Column(name = "ends_at", nullable = false, updatable = false)
    private Instant endsAt;

    @Column(name = "time_zone", nullable = false, updatable = false)
    private String timeZone;

    @Column(name = "refundable_until", updatable = false)
    private Instant refundableUntil;

    @Column(name = "total_price", nullable = false, updatable = false)
    private Long totalPrice;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    /** 결제 페이지 주소의 비밀값. 결제 링크를 만들기 전에는 없다. */
    @Column(name = "checkout_token")
    private String checkoutToken;

    /** 무료 예약에는 없다. */
    @Column(name = "payment_intent_id")
    private String paymentIntentId;

    /** 결제 페이지에서 고객이 입력한 이름과 연락처. 에이전트에게는 보여주지 않는다. */
    @Column(name = "customer_name")
    private String customerName;

    @Column(name = "customer_phone")
    private String customerPhone;

    /** 가장 최근의 취소 요청. 거절되거나 환불에 실패한 요청도 다시 요청할 때까지 남는다. */
    @OneToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "cancellation_id")
    private BookingCancellation cancellation;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** 기한이 지났지만 아직 만료 작업이 자리를 반환하지 않은 선점. 밖에서는 이미 만료된 것으로 본다. */
    public boolean isLapsedAt(Instant now) {
        return status.expires() && !now.isBefore(expiresAt);
    }

    public boolean isFree() {
        return totalPrice == 0;
    }

    /** @param paymentIntentId 무료 예약이면 null */
    public void awaitPayment(String checkoutToken, String paymentIntentId, Instant now) {
        this.checkoutToken = checkoutToken;
        this.paymentIntentId = paymentIntentId;
        moveTo(BookingStatus.AWAITING_PAYMENT, now);
    }

    public void enterContact(String name, String phone, Instant now) {
        customerName = name;
        customerPhone = phone;
        updatedAt = now;
    }

    public void startPayment(Instant now) {
        moveTo(BookingStatus.PAYMENT_PROCESSING, now);
    }

    public void confirm(Instant now) {
        moveTo(BookingStatus.CONFIRMED, now);
    }

    /** 결제한 금액을 모두 돌려준 뒤라 진행 중이던 취소도 함께 끝난다. */
    public void failPayment(Instant now) {
        if (cancellation != null && cancellation.getStatus().isPending()) {
            cancellation.complete(cancellation.getRefundAmount(), now);
        }
        moveTo(BookingStatus.PAYMENT_FAILED, now);
    }

    public void requestCancellation(BookingCancellation requested, Instant now) {
        cancellation = requested;
        updatedAt = now;
    }

    /** 이때부터 환불을 시작할 수 있다. 결정한 키와 사람 가운데 하나만 있다. */
    public void approveCancellation(String apiKeyId, String userId, Instant now) {
        cancellation.approve(apiKeyId, userId, now);
        updatedAt = now;
    }

    public void rejectCancellation(String apiKeyId, String userId, String reason, Instant now) {
        cancellation.reject(apiKeyId, userId, reason, now);
        updatedAt = now;
    }

    /** 결제사가 환불을 거절했다. 예약은 그대로 유효하다. */
    public void failCancellation(Instant now) {
        cancellation.fail(now);
        updatedAt = now;
    }

    /** 환불이 끝났다. */
    public void cancel(long refunded, Instant now) {
        cancellation.complete(refunded, now);
        moveTo(BookingStatus.CANCELLED, now);
    }

    public void release(Instant now) {
        moveTo(BookingStatus.RELEASED, now);
    }

    /** 만료 작업이 언제 돌았는지와 관계없이 기한을 만료 시각으로 남긴다. */
    public void expire() {
        moveTo(BookingStatus.EXPIRED, expiresAt);
    }

    private void moveTo(BookingStatus next, Instant at) {
        status = next;
        updatedAt = at;
    }
}
