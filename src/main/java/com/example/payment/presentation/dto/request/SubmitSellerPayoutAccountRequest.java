package com.example.payment.presentation.dto.request;

import com.example.payment.domain.model.marketplace.SellerBusinessType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class SubmitSellerPayoutAccountRequest {

    @Size(max = 500)
    private String accountRef;

    @NotBlank(message = "bankCode is required")
    @Size(max = 50)
    private String bankCode;

    @NotBlank(message = "bankName is required")
    @Size(max = 100)
    private String bankName;

    @NotBlank(message = "accountHolderName is required")
    @Size(max = 100)
    private String accountHolderName;

    @Pattern(regexp = "^$|\\d{4}", message = "accountLast4 must be four digits")
    private String accountLast4;

    @Size(max = 40)
    private String accountNumber;

    private SellerBusinessType businessType;

    @Size(max = 200)
    private String legalName;

    @Size(max = 30)
    private String businessRegistrationNumber;

    @Size(max = 255)
    private String contactEmail;

    @Size(max = 40)
    private String contactPhone;

    @Size(max = 1000)
    private String note;
}
