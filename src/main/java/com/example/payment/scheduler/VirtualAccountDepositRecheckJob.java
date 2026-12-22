package com.example.payment.scheduler;

import com.example.payment.application.service.VirtualAccountDepositService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 웹훅이 오지 않은 입금 취소, 늦은 입금, 다시 입금되지 않은 계좌를 찾는다. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "payment.toss.reconciliation.enabled", havingValue = "true", matchIfMissing = true)
public class VirtualAccountDepositRecheckJob {

    private final VirtualAccountDepositService deposits;

    @Scheduled(fixedDelayString = "${payment.toss.reconciliation.fixed-delay-ms:60000}")
    public void recheckDeposits() {
        deposits.recheckDue();
    }
}
