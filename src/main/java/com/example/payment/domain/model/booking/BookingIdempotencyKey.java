package com.example.payment.domain.model.booking;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;

/** 예약을 만든 요청의 멱등키. 예약과 함께 저장되므로 행이 있으면 그 요청은 성공한 것이다. */
@Entity
@IdClass(BookingIdempotencyKey.Key.class)
@Table(name = "booking_idempotency_keys")
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BookingIdempotencyKey {

    @Id
    @Column(name = "tenant_id")
    private String tenantId;

    @Id
    @Column(name = "idempotency_key")
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false)
    private String requestHash;

    @Column(name = "booking_id", nullable = false)
    private String bookingId;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Key implements Serializable {
        private String tenantId;
        private String idempotencyKey;
    }
}
