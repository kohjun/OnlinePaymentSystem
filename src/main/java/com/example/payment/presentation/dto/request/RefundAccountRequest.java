package com.example.payment.presentation.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/** 가상계좌로 결제한 구매자가 환불받을 계좌. 형식은 RefundAccountService가 검사한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RefundAccountRequest {

    private String bankCode;

    @ToString.Exclude
    private String accountNumber;

    @ToString.Exclude
    private String holderName;
}
