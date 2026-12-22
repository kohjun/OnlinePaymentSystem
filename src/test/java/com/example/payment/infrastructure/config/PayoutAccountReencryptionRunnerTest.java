package com.example.payment.infrastructure.config;

import com.example.payment.application.service.SellerPayoutAccountService;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PayoutAccountReencryptionRunnerTest {

    private final SellerPayoutAccountRepository accounts = mock(SellerPayoutAccountRepository.class);
    private final SellerPayoutAccountService service = mock(SellerPayoutAccountService.class);
    private final PayoutAccountReencryptionRunner runner = new PayoutAccountReencryptionRunner(accounts, service);

    @Test
    void oneUnreadableAccountDoesNotStopTheOthersOrTheApplication() {
        when(accounts.findSellerIdsWithLegacyAccountNumber()).thenReturn(List.of("BROKEN", "UNREADABLE", "READABLE"));
        when(service.reencryptAccountNumber("BROKEN")).thenThrow(new IllegalStateException("lock timeout"));
        when(service.reencryptAccountNumber("READABLE")).thenReturn(true);

        runner.run(null);

        verify(service).reencryptAccountNumber("UNREADABLE");
        verify(service).reencryptAccountNumber("READABLE");
    }

    @Test
    void nothingIsTouchedOnceEveryNumberHasMoved() {
        when(accounts.findSellerIdsWithLegacyAccountNumber()).thenReturn(List.of());

        runner.run(null);

        verify(service, never()).reencryptAccountNumber(any());
    }
}
