package com.example.payment.presentation.dto.request;

import com.example.payment.infrastructure.tenancy.TenantContextFilter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegisterMerchantRequest(
        @NotBlank(message = "고객사 번호를 적어 주세요.")
        @Pattern(regexp = TenantContextFilter.IDENTIFIER,
                message = "영문자나 숫자로 시작하고 영문자, 숫자, '.', '_', ':', '-'만 써서 64자까지입니다.") String tenantId,
        @NotBlank(message = "사업자 이름을 적어 주세요.")
        @Size(max = 100, message = "이름은 100자까지입니다.") String name
) {
}
