package com.example.payment.domain.model.booking;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.io.Serializable;
import java.time.Instant;

/**
 * 예약할 수 있는 시간 하나. 재고 엔진의 상품 하나({@link #productId})에 대응하며,
 * 가격은 products, 정원과 잔여 수량은 inventory에서 읽는다.
 */
@Entity
@IdClass(BookableSlot.Key.class)
@Table(name = "bookable_slots")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BookableSlot {

    @Id
    @Column(name = "tenant_id")
    private String tenantId;

    @Id
    @Column(name = "slot_id")
    private String slotId;

    @Column(name = "offering_id", nullable = false)
    private String offeringId;

    @Column(name = "product_id", nullable = false, updatable = false)
    private String productId;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "ends_at", nullable = false)
    private Instant endsAt;

    @Column(name = "time_zone", nullable = false)
    private String timeZone;

    @Enumerated(EnumType.STRING)
    @Column(name = "sales_status", nullable = false)
    private SlotSalesStatus salesStatus;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SlotSeating seating;

    @Column(name = "max_quantity_per_booking", nullable = false)
    private Integer maxQuantityPerBooking;

    @Column(name = "sales_end_at", nullable = false)
    private Instant salesEndAt;

    @Column(name = "refundable_until")
    private Instant refundableUntil;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Key implements Serializable {
        private String tenantId;
        private String slotId;
    }
}
