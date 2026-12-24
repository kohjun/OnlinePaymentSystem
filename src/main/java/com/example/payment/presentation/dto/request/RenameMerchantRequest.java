package com.example.payment.presentation.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RenameMerchantRequest(
        @NotBlank(message = "사업자 이름을 적어 주세요.")
        @Size(max = 100, message = "이름은 100자까지입니다.") String name
) {
}
