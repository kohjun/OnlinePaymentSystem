package com.example.payment.presentation.controller;

import com.example.payment.application.service.MarketplaceOrderService;
import com.example.payment.application.service.PayoutTransferClaimWriter;
import com.example.payment.application.service.SellerPayoutService;
import com.example.payment.application.service.SellerPayoutTransferGateway;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.infrastructure.gateway.TossPayoutJweCodec;
import com.example.payment.infrastructure.gateway.TossPayoutsSandboxGateway;
import com.example.payment.infrastructure.gateway.TossPayoutsSellerPayoutTransferGateway;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Local Toss v2 Sandbox diagnostic/trigger endpoints (active ONLY when TossPayoutsSandboxGateway is loaded).
 * Never registered in production where provider=TOSS_PAYOUTS.
 */
@RestController
@RequestMapping("/api/sandbox/toss-v2")
@ConditionalOnBean(TossPayoutsSandboxGateway.class)
@RequiredArgsConstructor
public class TossPayoutsSandboxController {

    private final TossPayoutsSandboxGateway sandboxGateway;
    private final SellerProfileRepository sellerProfileRepository;
    private final SellerPayoutAccountRepository sellerPayoutAccountRepository;
    private final SellerPayoutRepository sellerPayoutRepository;
    private final SellerPayoutTransferRepository sellerPayoutTransferRepository;
    private final SellerPayoutService sellerPayoutService;
    private final MarketplaceOrderService marketplaceOrderService;
    private final PayoutTransferClaimWriter payoutTransferClaimWriter;
    private final AuthorizationGuard authorizationGuard;
    private final ObjectMapper objectMapper;

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        authorizationGuard.requireAuthenticated();
        return ResponseEntity.ok(Map.of(
                "enabled", true,
                "provider", TossPayoutsSandboxGateway.PROVIDER_NAME,
                "jweMode", "dir/A256GCM"
        ));
    }

    @PostMapping("/sellers/{sellerId}/approve-kyc")
    public ResponseEntity<Map<String, Object>> approveSellerKyc(@PathVariable String sellerId) {
        authorizationGuard.requireSellerAccess(sellerId);
        SellerProfile seller = sellerProfileRepository.findById(sellerId)
                .orElseThrow(() -> new IllegalArgumentException("Seller not found: " + sellerId));
        String providerSellerId = seller.getProviderSellerId();
        if (providerSellerId == null || providerSellerId.isBlank()) {
            throw new IllegalArgumentException("Seller has not yet been registered with Toss /v2/sellers sandbox.");
        }
        sandboxGateway.updateSandboxSellerStatus(providerSellerId, ProviderSellerStatus.APPROVED);
        seller.setProviderSellerStatus(ProviderSellerStatus.APPROVED);
        seller.setProviderSellerSyncedAt(LocalDateTime.now());
        sellerProfileRepository.save(seller);
        SellerPayoutAccount account = sellerPayoutAccountRepository.findBySellerId(sellerId).orElse(null);
        if (account != null) {
            account.setProviderSellerStatus(ProviderSellerStatus.APPROVED);
            sellerPayoutAccountRepository.save(account);
        }
        return ResponseEntity.ok(Map.of(
                "sellerId", sellerId,
                "providerSellerId", providerSellerId,
                "providerSellerStatus", "APPROVED"
        ));
    }

    @PostMapping("/payouts/{payoutId}/settle")
    public ResponseEntity<Map<String, Object>> settleTransfer(
            @PathVariable String payoutId,
            @RequestParam(defaultValue = "COMPLETED") String outcome
    ) throws Exception {
        SellerPayout payout = sellerPayoutRepository.findById(payoutId)
                .orElseThrow(() -> new IllegalArgumentException("Payout not found: " + payoutId));
        authorizationGuard.requireSellerAccess(payout.getSellerId());
        SellerPayoutTransfer transfer = sellerPayoutTransferRepository.findCurrentByPayoutId(payoutId)
                .orElseThrow(() -> new IllegalArgumentException("Transfer has not been submitted yet for payout: " + payoutId));

        String normalizedOutcome = "FAILED".equalsIgnoreCase(outcome) ? "FAILED" : "COMPLETED";
        sandboxGateway.forceSandboxPayoutOutcome(
                transfer.getProviderTransferId(),
                transfer.getIdempotencyKey(),
                normalizedOutcome,
                "FAILED".equals(normalizedOutcome) ? "SANDBOX_BANK_REJECTED" : null,
                "FAILED".equals(normalizedOutcome) ? "Simulated bank failure in sandbox" : null
        );

        Map<String, Object> webhookBody = new LinkedHashMap<>();
        webhookBody.put("eventType", "payout.changed");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", transfer.getProviderTransferId());
        data.put("refPayoutId", transfer.getIdempotencyKey());
        data.put("status", normalizedOutcome);
        data.put("amount", Map.of("currency", transfer.getCurrency(), "value", transfer.getAmount()));
        if ("FAILED".equals(normalizedOutcome)) {
            data.put("error", Map.of("code", "SANDBOX_BANK_REJECTED", "message", "Simulated bank failure in sandbox"));
        }
        webhookBody.put("data", data);

        String jweWebhook = sandboxGateway.encryptWebhookEnvelope(webhookBody, "payout");
        JsonNode root = new TossPayoutJweCodec(objectMapper)
                .decryptEnvelope(jweWebhook, sandboxGateway.getEffectiveSecurityKey());
        JsonNode body = root.has("entityBody") ? root.get("entityBody") : root;
        JsonNode decryptedData = body.has("data") ? body.get("data") : body;
        BigDecimal observedAmount = decryptedData.path("amount").path("value").decimalValue();
        String observedCurrency = decryptedData.path("amount").path("currency").asString(transfer.getCurrency());
        SellerPayoutTransferGateway.TransferResult observed = new SellerPayoutTransferGateway.TransferResult(
                TossPayoutsSellerPayoutTransferGateway.mapTossPayoutStatus(normalizedOutcome),
                transfer.getProviderTransferId(),
                "FAILED".equals(normalizedOutcome) ? "SANDBOX_BANK_REJECTED: Simulated bank failure in sandbox" : null,
                transfer.getIdempotencyKey(),
                observedAmount,
                observedCurrency
        );
        SellerPayoutTransfer updated = payoutTransferClaimWriter.observe(transfer.getTransferId(), observed);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("payoutId", payoutId);
        result.put("outcome", normalizedOutcome);
        result.put("transferStatus", updated.getStatus().name());
        result.put("providerTransferId", updated.getProviderTransferId());
        result.put("jweEncryptedLength", jweWebhook.length());
        return ResponseEntity.ok(result);
    }

    @PostMapping("/settlement-cycle/run")
    public ResponseEntity<Map<String, Object>> runSettlementCycleNow() {
        authorizationGuard.requireAdmin();
        int autoConfirmed = marketplaceOrderService.autoConfirmDueOrders(LocalDateTime.now());
        int submitted = sellerPayoutService.releaseDueScheduledPayouts(LocalDate.now());
        return ResponseEntity.ok(Map.of(
                "autoConfirmedOrders", autoConfirmed,
                "submittedPayouts", submitted
        ));
    }
}
