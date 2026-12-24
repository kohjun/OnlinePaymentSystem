package com.example.payment.presentation.controller;

import com.example.payment.application.service.merchant.MerchantService;
import com.example.payment.application.service.merchant.MerchantService.TenantIdTakenException;
import com.example.payment.domain.model.merchant.Merchant;
import com.example.payment.domain.model.merchant.MerchantStatus;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import com.example.payment.presentation.dto.request.RegisterMerchantRequest;
import com.example.payment.presentation.dto.request.RenameMerchantRequest;
import com.example.payment.presentation.dto.response.MerchantResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;

/** 이 배포에서 예약을 받을 다른 사업자의 등록. 배포를 운영하는 관리자만 쓰고, 사업자의 예약과 고객은 여기서 보이지 않는다. */
@RestController
@RequestMapping("/api/admin/merchants")
@RequiredArgsConstructor
public class AdminMerchantController {

    private final MerchantService merchants;
    private final AuthorizationGuard authorizationGuard;

    @GetMapping
    public List<MerchantResponse> list() {
        authorizationGuard.requireAdmin();
        return merchants.list().stream().map(MerchantResponse::of).toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public MerchantResponse register(@Valid @RequestBody RegisterMerchantRequest request) {
        authorizationGuard.requireAdmin();
        try {
            return MerchantResponse.of(merchants.register(request.tenantId(), request.name().trim()));
        } catch (TenantIdTakenException taken) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, taken.getMessage());
        }
    }

    @PutMapping("/{tenantId}")
    public MerchantResponse rename(@PathVariable String tenantId, @Valid @RequestBody RenameMerchantRequest request) {
        authorizationGuard.requireAdmin();
        return found(merchants.rename(tenantId, request.name().trim()));
    }

    @PostMapping("/{tenantId}/suspend")
    public MerchantResponse suspend(@PathVariable String tenantId) {
        authorizationGuard.requireAdmin();
        return found(merchants.changeStatus(tenantId, MerchantStatus.SUSPENDED));
    }

    @PostMapping("/{tenantId}/resume")
    public MerchantResponse resume(@PathVariable String tenantId) {
        authorizationGuard.requireAdmin();
        return found(merchants.changeStatus(tenantId, MerchantStatus.ACTIVE));
    }

    private MerchantResponse found(Optional<Merchant> merchant) {
        return merchant.map(MerchantResponse::of)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "등록하지 않은 사업자입니다."));
    }
}
