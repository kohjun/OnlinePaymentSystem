package com.example.payment.domain.model.merchant;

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
import lombok.Setter;

import java.time.Instant;

/** 이 배포에 등록해 예약을 받는 사업자. 마켓을 운영하는 고객사는 등록하지 않는다. */
@Entity
@Table(name = "merchants")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Merchant {

    /** 로그인 토큰의 고객사 클레임과 같은 값. 등록한 뒤에는 바꾸지 않는다. */
    @Id
    @Column(name = "tenant_id")
    private String tenantId;

    /** 결제 페이지에서 고객에게도 보인다. */
    @Column(nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MerchantStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public boolean isActive() {
        return status == MerchantStatus.ACTIVE;
    }
}
