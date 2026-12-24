package com.example.payment.presentation.dto.response;

import com.example.payment.domain.model.merchant.Merchant;
import com.example.payment.infrastructure.security.EverySalePrincipal;
import lombok.Builder;
import lombok.Data;

import java.util.Set;

@Data
@Builder
public class MeResponse {
    private String userId;
    private String customerId;
    private String sellerId;
    private Set<String> roles;
    private UserAccountResponse user;
    private BuyerProfileResponse buyerProfile;
    private SellerResponse sellerProfile;
    /** 마켓이 아닌 다른 사업자의 예약 담당자일 때만 있다. */
    private MerchantResponse merchant;

    public static MeResponse ofMerchant(EverySalePrincipal principal, Merchant merchant) {
        return MeResponse.builder().userId(principal.userId()).customerId(principal.customerId())
                .roles(principal.roles()).merchant(MerchantResponse.of(merchant)).build();
    }
}
