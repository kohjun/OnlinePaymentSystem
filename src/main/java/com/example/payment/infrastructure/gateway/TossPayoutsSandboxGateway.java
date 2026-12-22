package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.SellerOnboardingGateway;
import com.example.payment.application.service.SellerPayoutTransferGateway;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local Toss Payments v2 Sellers / Payouts sandbox simulator.
 * Exercises real JWE (alg=dir, enc=A256GCM) encryption/decryption roundtrips and
 * realistic asynchronous APPROVAL_REQUIRED -> APPROVED & REQUESTED -> COMPLETED states
 * without pretending to be production-ready (providerContractVerified() is always false).
 */
@Component
@ConditionalOnProperty(name = "app.payout.transfer.provider", havingValue = "TOSS_PAYOUTS_SANDBOX")
@Slf4j
public class TossPayoutsSandboxGateway implements SellerPayoutTransferGateway, SellerOnboardingGateway {

    public static final String PROVIDER_NAME = "TOSS_PAYOUTS_SANDBOX";

    private final TossPayoutJweCodec jweCodec;
    private final TossPayoutsProperties properties;
    private final String effectiveSecurityKey;

    private final Map<String, SandboxSeller> sellersById = new ConcurrentHashMap<>();
    private final Map<String, SandboxSeller> sellersByRef = new ConcurrentHashMap<>();
    private final Map<String, SandboxPayout> payoutsByRef = new ConcurrentHashMap<>();
    private final Map<String, SandboxPayout> payoutsById = new ConcurrentHashMap<>();

    public TossPayoutsSandboxGateway(TossPayoutJweCodec jweCodec, TossPayoutsProperties properties) {
        this.jweCodec = jweCodec;
        this.properties = properties;
        String configuredKey = properties != null ? properties.getSecurityKey() : null;
        this.effectiveSecurityKey = (configuredKey != null && jweCodec.isValidSecurityKey(configuredKey))
                ? configuredKey.trim()
                : TossPayoutJweCodec.generateSandboxHexKey();
    }

    @Override
    public String providerName() {
        return PROVIDER_NAME;
    }

    @Override
    public boolean providerContractVerified() {
        // Sandbox simulator is strictly non-production; production distribution gate requires real TOSS_PAYOUTS credentials.
        return false;
    }

    @Override
    public boolean supports(String provider) {
        return PROVIDER_NAME.equalsIgnoreCase(provider);
    }

    @Override
    public SellerOnboardingResult registerSeller(SellerOnboardingRequest request) {
        if (request == null || request.refSellerId() == null || request.refSellerId().isBlank()) {
            return new SellerOnboardingResult(false, PROVIDER_NAME, null, null, ProviderSellerStatus.REJECTED,
                    "INVALID_SELLER_REQUEST", "refSellerId is required");
        }
        SandboxSeller existing = sellersByRef.get(request.refSellerId());
        if (existing != null) {
            return existing.toResult();
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("refSellerId", request.refSellerId());
        payload.put("businessType", request.businessType().name());
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("bankCode", request.bankCode());
        account.put("accountNumber", request.accountNumber());
        account.put("holderName", request.holderName());
        payload.put("account", account);
        if (request.businessType().name().equals("INDIVIDUAL")) {
            payload.put("individual", Map.of(
                    "name", fallback(request.legalName(), request.holderName()),
                    "email", fallback(request.email(), "seller@everysale.local"),
                    "phone", fallback(request.phone(), "01000000000")
            ));
        } else {
            payload.put("company", Map.of(
                    "name", fallback(request.businessName(), request.legalName()),
                    "representativeName", fallback(request.legalName(), request.holderName()),
                    "businessRegistrationNumber", fallback(request.businessRegistrationNumber(), "0000000000")
            ));
        }

        String jwe = jweCodec.encrypt(payload, effectiveSecurityKey);
        JsonNode verified = jweCodec.decryptEnvelope(jwe, effectiveSecurityKey);
        String refSellerId = verified.path("refSellerId").asString(request.refSellerId());

        String providerSellerId = "ts_sbx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        SandboxSeller created = new SandboxSeller(providerSellerId, refSellerId, ProviderSellerStatus.APPROVAL_REQUIRED);
        sellersById.put(providerSellerId, created);
        sellersByRef.put(refSellerId, created);

        log.info("Registered seller in local Toss v2 JWE sandbox: sellerId={}, providerSellerId={}, status={}",
                request.sellerId(), providerSellerId, created.status);
        return created.toResult();
    }

    @Override
    public SellerOnboardingResult getSellerStatus(String providerSellerId) {
        SandboxSeller seller = sellersById.get(providerSellerId);
        if (seller == null) {
            return new SellerOnboardingResult(false, PROVIDER_NAME, providerSellerId, null,
                    ProviderSellerStatus.UNREGISTERED, "SELLER_NOT_FOUND", "Sandbox seller not found");
        }
        return seller.toResult();
    }

    public SellerOnboardingResult updateSandboxSellerStatus(String providerSellerId, ProviderSellerStatus newStatus) {
        SandboxSeller seller = sellersById.get(providerSellerId);
        if (seller == null) {
            seller = new SandboxSeller(providerSellerId, providerSellerId, newStatus);
            sellersById.put(providerSellerId, seller);
            sellersByRef.put(providerSellerId, seller);
        } else {
            seller.status = newStatus;
        }
        return seller.toResult();
    }

    @Override
    public TransferResult transfer(TransferRequest request) {
        if (request == null || request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
            return new TransferResult(PayoutTransferStatus.FAILED, null, "INVALID_REQUEST: idempotencyKey is required",
                    null, request == null ? null : request.amount(), request == null ? null : request.currency());
        }
        if (request.amount() == null || request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            return new TransferResult(PayoutTransferStatus.FAILED, null, "INVALID_AMOUNT: Transfer amount must be positive",
                    request.idempotencyKey(), request.amount(), request.currency());
        }
        SandboxPayout existing = payoutsByRef.get(request.idempotencyKey());
        if (existing != null) {
            return existing.toTransferResult();
        }

        String scheduleType = request.scheduleType() != null ? request.scheduleType()
                : (properties != null ? properties.getDefaultScheduleType() : "SCHEDULED");
        LocalDate payoutDate = request.payoutDate() != null ? request.payoutDate() : LocalDate.now();
        String destination = request.providerSellerId() != null && !request.providerSellerId().isBlank()
                ? request.providerSellerId()
                : request.accountRef();

        Map<String, Object> payoutItem = new LinkedHashMap<>();
        payoutItem.put("refPayoutId", request.idempotencyKey());
        payoutItem.put("destination", destination);
        payoutItem.put("scheduleType", scheduleType);
        payoutItem.put("payoutDate", payoutDate.toString());
        payoutItem.put("amount", Map.of("currency", request.currency(), "value", request.amount()));
        payoutItem.put("transactionDescription",
                request.transactionDescription() != null ? request.transactionDescription() : "EverySale 정산금");

        String encryptedRequest = jweCodec.encrypt(List.of(payoutItem), effectiveSecurityKey);
        JsonNode decryptedRequest = jweCodec.decryptEnvelope(encryptedRequest, effectiveSecurityKey);
        if (!decryptedRequest.isArray() || decryptedRequest.isEmpty()) {
            throw new IllegalStateException("Sandbox JWE payout envelope verification failed");
        }

        String providerTransferId = "tp_sbx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        SandboxPayout created = new SandboxPayout(
                providerTransferId,
                request.idempotencyKey(),
                request.amount(),
                request.currency(),
                "REQUESTED",
                null,
                null
        );
        payoutsByRef.put(request.idempotencyKey(), created);
        payoutsById.put(providerTransferId, created);

        log.info("Queued async Toss v2 sandbox payout via JWE: payoutId={}, providerTransferId={}, amount={}, schedule={}",
                request.payoutId(), providerTransferId, request.amount(), scheduleType);
        return created.toTransferResult();
    }

    @Override
    public TransferResult getStatus(String providerTransferId, String idempotencyKey) {
        SandboxPayout found = (idempotencyKey != null ? payoutsByRef.get(idempotencyKey) : null);
        if (found == null && providerTransferId != null) {
            found = payoutsById.get(providerTransferId);
        }
        if (found == null) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, providerTransferId,
                    "PAYOUT_NOT_FOUND: Sandbox payout transfer not found yet", idempotencyKey, null, null);
        }
        int poll = found.pollCount.incrementAndGet();
        if ("REQUESTED".equals(found.providerStatus)) {
            found.providerStatus = "IN_PROGRESS";
        } else if ("IN_PROGRESS".equals(found.providerStatus) && poll >= 2) {
            found.providerStatus = "COMPLETED";
        }
        return found.toTransferResult();
    }

    public TransferResult forceSandboxPayoutOutcome(String providerTransferId, String idempotencyKey, String providerStatus,
                                                    String failureCode, String failureMessage) {
        SandboxPayout found = (idempotencyKey != null ? payoutsByRef.get(idempotencyKey) : null);
        if (found == null && providerTransferId != null) {
            found = payoutsById.get(providerTransferId);
        }
        if (found == null) {
            return null;
        }
        found.providerStatus = providerStatus;
        found.failureCode = failureCode;
        found.failureMessage = failureMessage;
        return found.toTransferResult();
    }

    public String encryptWebhookEnvelope(Map<String, Object> entityBody, String entityType) {
        Map<String, Object> envelope = Map.of(
                "version", "2026-01-01",
                "entityType", entityType,
                "entityBody", entityBody
        );
        return jweCodec.encrypt(envelope, effectiveSecurityKey);
    }

    public String getEffectiveSecurityKey() {
        return effectiveSecurityKey;
    }

    private String fallback(String candidate, String defaultValue) {
        return candidate != null && !candidate.isBlank() ? candidate : defaultValue;
    }

    private static final class SandboxSeller {
        final String providerSellerId;
        final String refSellerId;
        volatile ProviderSellerStatus status;

        SandboxSeller(String providerSellerId, String refSellerId, ProviderSellerStatus status) {
            this.providerSellerId = providerSellerId;
            this.refSellerId = refSellerId;
            this.status = status;
        }

        SellerOnboardingResult toResult() {
            return new SellerOnboardingResult(
                    status != ProviderSellerStatus.REJECTED,
                    PROVIDER_NAME,
                    providerSellerId,
                    refSellerId,
                    status,
                    null,
                    null
            );
        }
    }

    private static final class SandboxPayout {
        final String providerTransferId;
        final String refPayoutId;
        final BigDecimal amount;
        final String currency;
        final AtomicInteger pollCount = new AtomicInteger(0);
        volatile String providerStatus;
        volatile String failureCode;
        volatile String failureMessage;

        SandboxPayout(String providerTransferId, String refPayoutId, BigDecimal amount, String currency,
                      String providerStatus, String failureCode, String failureMessage) {
            this.providerTransferId = providerTransferId;
            this.refPayoutId = refPayoutId;
            this.amount = amount;
            this.currency = currency;
            this.providerStatus = providerStatus;
            this.failureCode = failureCode;
            this.failureMessage = failureMessage;
        }

        TransferResult toTransferResult() {
            PayoutTransferStatus mapped = switch (providerStatus) {
                case "COMPLETED" -> PayoutTransferStatus.SUCCEEDED;
                case "REQUESTED", "IN_PROGRESS" -> PayoutTransferStatus.PROCESSING;
                case "FAILED", "CANCELED" -> PayoutTransferStatus.FAILED;
                default -> PayoutTransferStatus.UNKNOWN;
            };
            String combinedReason = failureCode != null
                    ? (failureMessage != null ? failureCode + ": " + failureMessage : failureCode)
                    : failureMessage;
            return new TransferResult(mapped, providerTransferId, combinedReason, refPayoutId, amount, currency);
        }
    }
}
