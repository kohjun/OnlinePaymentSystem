package com.example.payment.domain.model.merchant;

public enum MerchantStatus {
    ACTIVE,
    /** API 키와 담당자의 로그인이 통하지 않는다. 이미 받은 예약은 그대로 둔다. */
    SUSPENDED
}
