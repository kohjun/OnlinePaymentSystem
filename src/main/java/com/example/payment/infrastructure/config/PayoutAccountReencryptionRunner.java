package com.example.payment.infrastructure.config;

import com.example.payment.application.service.SellerPayoutAccountService;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/** 토스 보안 키로 암호화해 둔 계좌번호를 전용 키로 옮긴다. 이 작업이 끝나야 토스 보안 키를 교체할 수 있다. */
@Slf4j
@Component
@RequiredArgsConstructor
public class PayoutAccountReencryptionRunner implements ApplicationRunner {

    private final SellerPayoutAccountRepository accounts;
    private final SellerPayoutAccountService accountService;

    @Override
    public void run(ApplicationArguments args) {
        List<String> sellerIds = accounts.findSellerIdsWithLegacyAccountNumber();
        int unreadable = 0;
        for (String sellerId : sellerIds) {
            try {
                if (!accountService.reencryptAccountNumber(sellerId)) {
                    unreadable++;
                }
            } catch (RuntimeException e) {
                unreadable++;
                log.warn("Payout account number re-encryption failed: sellerId={}, reason={}",
                        sellerId, e.getClass().getSimpleName());
            }
        }
        if (unreadable > 0) {
            log.error("Payout account numbers could not be re-encrypted: remaining={}, checked={}. "
                    + "Do not rotate the Toss security key until this reaches zero.", unreadable, sellerIds.size());
        } else if (!sellerIds.isEmpty()) {
            log.info("Payout account numbers re-encrypted with the dedicated key: {}", sellerIds.size());
        }
    }
}
