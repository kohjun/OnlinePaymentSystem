package com.example.payment.application.service.merchant;

import com.example.payment.domain.model.merchant.Merchant;
import com.example.payment.domain.model.merchant.MerchantStatus;
import com.example.payment.domain.repository.MerchantRepository;
import com.example.payment.infrastructure.security.SecurityAuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 한 배포에서 예약을 받는 사업자들.
 *
 * 마켓은 배포를 운영하는 고객사 하나만 쓴다. 다른 사업자는 관리자가 등록해야 하고, 예약 API와 예약 관리만 쓴다.
 * 고객사를 하나로 고정하지 않은 개발용 설정에서는 등록하지 않은 고객사도 받는다.
 */
@Service
public class MerchantService {

    private final MerchantRepository merchants;
    private final SecurityAuditService audit;
    private final boolean singleTenant;
    private final String operatorTenantId;

    public MerchantService(MerchantRepository merchants,
                           SecurityAuditService audit,
                           @Value("${app.tenancy.mode:DEMO}") String tenancyMode,
                           @Value("${app.tenancy.allowed-tenant-id:}") String allowedTenantId,
                           @Value("${app.tenancy.default-tenant-id:everysale-demo}") String defaultTenantId) {
        this.merchants = merchants;
        this.audit = audit;
        this.singleTenant = "SINGLE_TENANT".equalsIgnoreCase(tenancyMode.trim());
        this.operatorTenantId = (singleTenant ? allowedTenantId : defaultTenantId).trim();
    }

    /** 이미 쓰는 고객사 번호다. */
    public static class TenantIdTakenException extends RuntimeException {
        TenantIdTakenException() {
            super("이미 쓰고 있는 고객사 번호입니다.");
        }
    }

    /** 이 배포가 그 고객사의 API 키를 받는지. 중지한 사업자의 키는 받지 않는다. */
    public boolean isServed(String tenantId) {
        return isOperator(tenantId)
                || merchants.findById(tenantId).map(Merchant::isActive).orElse(!singleTenant);
    }

    /** 고객이 낸 돈이 그 고객사에 들어가는지. 결제 계정은 배포에 하나이고 운영하는 고객사의 것이다. */
    public boolean canTakePayments(String tenantId) {
        return isOperator(tenantId) || (!singleTenant && !merchants.existsById(tenantId));
    }

    /** 고객사를 하나로 고정한 배포에서 함께 받는 다른 사업자인지. 중지했으면 아니다. */
    public boolean isHosted(String tenantId) {
        return singleTenant && find(tenantId).filter(Merchant::isActive).isPresent();
    }

    /** 등록한 사업자. 운영하는 고객사이거나 등록하지 않은 고객사면 비어 있다. */
    public Optional<Merchant> find(String tenantId) {
        return isOperator(tenantId) ? Optional.empty() : merchants.findById(tenantId);
    }

    public List<Merchant> list() {
        return merchants.findAllByOrderByCreatedAtDescTenantIdAsc();
    }

    /** @throws TenantIdTakenException 등록했거나 이 배포를 운영하는 고객사의 번호일 때 */
    @Transactional
    public Merchant register(String tenantId, String name) {
        if (isOperator(tenantId) || merchants.insertIfAbsent(tenantId, name, now()) == 0) {
            throw new TenantIdTakenException();
        }
        audit.recordGranted("MERCHANT_REGISTERED", "MERCHANT", tenantId);
        return merchants.findById(tenantId).orElseThrow();
    }

    /** @return 등록하지 않은 고객사면 비어 있다 */
    @Transactional
    public Optional<Merchant> rename(String tenantId, String name) {
        return change(tenantId, "MERCHANT_RENAMED", merchant -> merchant.setName(name));
    }

    /**
     * 중지하거나 다시 연다. 다음 요청부터 바로 적용된다.
     *
     * @return 등록하지 않은 고객사면 비어 있다
     */
    @Transactional
    public Optional<Merchant> changeStatus(String tenantId, MerchantStatus status) {
        return change(tenantId, status == MerchantStatus.ACTIVE ? "MERCHANT_RESUMED" : "MERCHANT_SUSPENDED",
                merchant -> merchant.setStatus(status));
    }

    private Optional<Merchant> change(String tenantId, String action, Consumer<Merchant> edit) {
        Optional<Merchant> found = merchants.findForUpdate(tenantId);
        found.ifPresent(merchant -> {
            edit.accept(merchant);
            merchant.setUpdatedAt(now());
            audit.recordGranted(action, "MERCHANT", tenantId);
        });
        return found;
    }

    private boolean isOperator(String tenantId) {
        return operatorTenantId.equals(tenantId);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
