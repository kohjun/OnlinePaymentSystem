package com.example.payment.application.service.merchant;

import com.example.payment.application.service.merchant.MerchantService.TenantIdTakenException;
import com.example.payment.domain.model.merchant.Merchant;
import com.example.payment.domain.model.merchant.MerchantStatus;
import com.example.payment.domain.repository.MerchantRepository;
import com.example.payment.infrastructure.security.SecurityAuditService;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MerchantServiceTest {

    private final MerchantRepository repository = mock(MerchantRepository.class);
    private final MerchantService production = service("SINGLE_TENANT");
    private final MerchantService demo = service("DEMO");

    @Test
    void productionServesTheOperatorAndActiveMerchants() {
        stored("shop", MerchantStatus.ACTIVE);
        stored("closed", MerchantStatus.SUSPENDED);

        //                                   운영 고객사, 등록함, 중지함, 등록하지 않음
        assertServed(production, true, true, false, false);
        assertServed(demo, true, true, false, true);
        assertHosted(production, false, true, false, false);
        assertHosted(demo, false, false, false, false);
    }

    @Test
    void onlyTheOperatorIsPaidThroughTheDeploymentsPaymentAccount() {
        stored("shop", MerchantStatus.ACTIVE);

        assertTrue(production.canTakePayments("operator"));
        assertEquals(false, production.canTakePayments("shop"));
        assertEquals(false, production.canTakePayments("unknown"));
        assertTrue(demo.canTakePayments("operator"));
        assertEquals(false, demo.canTakePayments("shop"));
        assertTrue(demo.canTakePayments("unknown"));
    }

    @Test
    void tenantIdsInUseCannotBeRegisteredAgain() {
        stored("shop", MerchantStatus.SUSPENDED);

        assertThrows(TenantIdTakenException.class, () -> production.register("operator", "공방"));
        assertThrows(TenantIdTakenException.class, () -> production.register("shop", "공방"));
        verify(repository, never()).insertIfAbsent(eq("operator"), any(), any());
    }

    private void assertServed(MerchantService service, boolean... expected) {
        assertEquals(expected[0], service.isServed("operator"));
        assertEquals(expected[1], service.isServed("shop"));
        assertEquals(expected[2], service.isServed("closed"));
        assertEquals(expected[3], service.isServed("unknown"));
    }

    private void assertHosted(MerchantService service, boolean... expected) {
        assertEquals(expected[0], service.isHosted("operator"));
        assertEquals(expected[1], service.isHosted("shop"));
        assertEquals(expected[2], service.isHosted("closed"));
        assertEquals(expected[3], service.isHosted("unknown"));
    }

    private void stored(String tenantId, MerchantStatus status) {
        when(repository.existsById(tenantId)).thenReturn(true);
        when(repository.findById(tenantId)).thenReturn(Optional.of(
                Merchant.builder().tenantId(tenantId).name("공방").status(status).build()));
    }

    /** 운영 설정은 고정한 고객사가, 개발용 설정은 기본 고객사가 배포를 운영한다. */
    private MerchantService service(String mode) {
        boolean pinned = mode.equals("SINGLE_TENANT");
        return new MerchantService(repository, mock(SecurityAuditService.class), mode,
                pinned ? "operator" : "", pinned ? "everysale-demo" : "operator");
    }
}
