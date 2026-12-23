package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.TossWebhookEvent;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.domain.repository.TossWebhookEventRepository;
import com.example.payment.infrastructure.gateway.TossPayoutJweCodec;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import com.example.payment.infrastructure.gateway.TossPaymentsGateway;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.util.IdGenerator;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class TossWebhookService {

    private static final Set<String> SUPPORTED_EVENTS = Set.of(
            "PAYMENT_STATUS_CHANGED",
            "CANCEL_STATUS_CHANGED",
            "DEPOSIT_CALLBACK",
            "payout.changed",
            "seller.changed",
            "PAYOUT.CHANGED",
            "SELLER.CHANGED"
    );

    private static final Set<String> PAYMENT_EVENTS = Set.of(
            "PAYMENT_STATUS_CHANGED",
            "CANCEL_STATUS_CHANGED",
            "DEPOSIT_CALLBACK"
    );

    private final TossWebhookEventRepository webhookEventRepository;
    private final PaymentRecordRepository paymentRecordRepository;
    private final TossPaymentIntentService tossPaymentIntentService;
    private final MarketplaceOrderService marketplaceOrderService;
    private final TossPaymentsGateway tossPaymentsGateway;
    private final TossPaymentsProperties tossProperties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final RefundLedgerWriter refunds;
    private final RefundRecoveryService refundRecovery;

    private TossPayoutJweCodec jweCodec;
    private TossPayoutsProperties tossPayoutsProperties;
    private SellerPayoutTransferRepository payoutTransferRepository;
    private SellerPayoutRepository sellerPayoutRepository;
    private PayoutTransferClaimWriter payoutTransferClaimWriter;
    private SellerProfileRepository sellerProfileRepository;
    private SellerPayoutAccountRepository sellerPayoutAccountRepository;
    private MarketplaceNotificationService notificationService;
    private ObjectProvider<SellerPayoutTransferGateway> payoutTransferGatewayProvider;
    private ObjectProvider<SellerOnboardingGateway> onboardingGatewayProvider;
    private PlatformTransactionManager transactionManager;
    private VirtualAccountDepositService deposits;

    @Autowired(required = false)
    public void setDeposits(VirtualAccountDepositService deposits) {
        this.deposits = deposits;
    }

    @Autowired(required = false)
    public void setSettlementWebhookDependencies(
            TossPayoutJweCodec jweCodec,
            TossPayoutsProperties tossPayoutsProperties,
            SellerPayoutTransferRepository payoutTransferRepository,
            SellerPayoutRepository sellerPayoutRepository,
            PayoutTransferClaimWriter payoutTransferClaimWriter,
            SellerProfileRepository sellerProfileRepository,
            SellerPayoutAccountRepository sellerPayoutAccountRepository,
            MarketplaceNotificationService notificationService,
            ObjectProvider<SellerPayoutTransferGateway> payoutTransferGatewayProvider,
            ObjectProvider<SellerOnboardingGateway> onboardingGatewayProvider,
            PlatformTransactionManager transactionManager
    ) {
        this.jweCodec = jweCodec;
        this.tossPayoutsProperties = tossPayoutsProperties;
        this.payoutTransferRepository = payoutTransferRepository;
        this.sellerPayoutRepository = sellerPayoutRepository;
        this.payoutTransferClaimWriter = payoutTransferClaimWriter;
        this.sellerProfileRepository = sellerProfileRepository;
        this.sellerPayoutAccountRepository = sellerPayoutAccountRepository;
        this.notificationService = notificationService;
        this.payoutTransferGatewayProvider = payoutTransferGatewayProvider;
        this.onboardingGatewayProvider = onboardingGatewayProvider;
        this.transactionManager = transactionManager;
    }

    @Transactional
    public WebhookReceipt receive(String token, String rawPayload) {
        if (!tossProperties.getWebhook().isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Toss webhook is disabled.");
        }
        if (!hasText(tossProperties.getWebhook().getPathToken())
                || !tossProperties.getWebhook().getPathToken().equals(token)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Toss webhook endpoint was not found.");
        }

        String decryptedJson = maybeDecryptWebhookPayload(rawPayload);
        JsonNode root = parse(decryptedJson);
        JsonNode body = root.has("entityBody") && root.get("entityBody").isObject() ? root.get("entityBody") : root;
        JsonNode data = body.has("data") && body.get("data").isObject() ? body.get("data") : body;
        String eventType = firstText(body, "eventType", "eventName", "type");
        if (!hasText(eventType)) {
            eventType = firstText(root, "eventType", "eventName", "type");
        }
        if (!hasText(eventType) && hasText(firstText(body, "secret"))
                && hasText(firstText(body, "orderId")) && hasText(firstText(body, "status"))) {
            eventType = "DEPOSIT_CALLBACK";
        }
        eventType = defaultText(eventType, "UNKNOWN");

        String paymentKey = firstText(data, "paymentKey");
        String orderId = firstText(data, "orderId");
        String paymentStatus = firstText(data, "status", "paymentStatus");
        String resourceId = firstText(data, "id", "refPayoutId", "refSellerId", "orderId");
        String dedupeKey = dedupeKey(root, data, eventType, paymentKey, orderId, paymentStatus, decryptedJson);

        TossWebhookEvent event = webhookEventRepository.findByDedupeKey(dedupeKey).orElse(null);
        if (event == null) {
            event = webhookEventRepository.save(TossWebhookEvent.builder()
                    .eventId("TOSS-WH-" + IdGenerator.generateEventId())
                    .dedupeKey(dedupeKey)
                    .eventType(eventType)
                    .paymentKey(paymentKey)
                    .orderId(orderId)
                    .paymentStatus(paymentStatus)
                    .resourceId(resourceId)
                    .rawPayload(decryptedJson)
                    .processingStatus("PENDING")
                    .attemptCount(0)
                    .receivedAt(LocalDateTime.now())
                    .build());
            increment("everysale.toss.webhook.received", eventType);
        }

        return new WebhookReceipt(event.getEventId(), event.getDedupeKey(), event.getProcessingStatus());
    }

    public int processPendingEvents() {
        webhookEventRepository.recoverStale(LocalDateTime.now());
        List<TossWebhookEvent> events = webhookEventRepository
                .findByProcessingStatusInAndAttemptCountLessThanOrderByReceivedAtAsc(
                        List.of("PENDING", "FAILED"),
                        tossProperties.getWebhook().getMaxRetry(),
                        PageRequest.of(0, 50)
                );
        int processed = 0;
        for (TossWebhookEvent event : events) {
            processEvent(event);
            processed++;
        }
        return processed;
    }

    public void processEvent(TossWebhookEvent event) {
        String token = java.util.UUID.randomUUID().toString();
        if (webhookEventRepository.claim(event.getEventId(), token, LocalDateTime.now().plusMinutes(2)) != 1) return;
        try {
            if (PAYMENT_EVENTS.contains(event.getEventType())) {
                PaymentGatewayResult observed = hasText(event.getPaymentKey())
                        ? tossPaymentsGateway.getPaymentStatus(event.getPaymentKey())
                        : tossPaymentsGateway.getPaymentStatusByPaymentId(event.getOrderId());
                if (observed == null || observed.observation() == PaymentGatewayResult.Observation.UNKNOWN) {
                    throw new IllegalStateException("Provider status is not confirmed");
                }
                if ((hasText(event.getPaymentKey()) && !event.getPaymentKey().equals(observed.getTransactionId()))
                        || (hasText(event.getOrderId()) && !event.getOrderId().equals(observed.getOrderId()))) {
                    throw new IllegalStateException("Provider webhook reference mismatch");
                }
                applyPaymentObservation(observed);
            } else if ("payout.changed".equalsIgnoreCase(event.getEventType())) {
                processPayoutChangedEvent(event);
            } else if ("seller.changed".equalsIgnoreCase(event.getEventType())) {
                processSellerChangedEvent(event);
            }
            webhookEventRepository.finish(event.getEventId(), token, "SUCCEEDED", null, LocalDateTime.now());
            increment("everysale.toss.webhook.processed", event.getEventType());
        } catch (Exception failure) {
            webhookEventRepository.finish(event.getEventId(), token, "FAILED", "Provider recovery requires verification", LocalDateTime.now());
            increment("everysale.toss.webhook.failed", event.getEventType());
            log.warn("Webhook recovery deferred: eventId={}", event.getEventId());
        }
    }

    private void applyPaymentObservation(PaymentGatewayResult observed) {
        // 입금 전에 취소된 가상계좌는 받은 돈이 없으므로 환불 장부가 아니라 결제 거절로 처리한다.
        boolean refunded = (observed.observation() == PaymentGatewayResult.Observation.REFUNDED && !observed.cancelledBeforeDeposit())
                || observed.observation() == PaymentGatewayResult.Observation.PARTIALLY_REFUNDED;
        if (refunded) {
            PaymentRecord payment = paymentRecordRepository.findByTransactionId(observed.getTransactionId())
                    .orElseThrow(() -> new IllegalStateException("Local payment recovery required"));
            refunds.observe(payment.getPaymentId(), observed, null, false);
            refundRecovery.recoverPayment(payment.getPaymentId());
            return;
        }
        if (deposits != null && deposits.apply(observed)) {
            return;
        }
        CompleteReservationResponse recovered = tossPaymentIntentService.recoverIntentByProviderReference(
                observed.getTransactionId(), observed.getOrderId());
        if (recovered == null || !observed.usesVirtualAccount()
                || observed.observation() == PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT) {
            return;
        }
        boolean deposited = observed.observation() == PaymentGatewayResult.Observation.APPROVED;
        if (!recovered.isTerminal() || (deposited && !"SUCCESS".equals(recovered.getStatus())
                && (deposits == null || !deposits.apply(observed)))) {
            // 입금이나 취소가 주문에 반영될 때까지 이벤트를 다시 처리한다.
            throw new IllegalStateException("Deposit is not reflected in the order yet");
        }
    }

    private void processPayoutChangedEvent(TossWebhookEvent event) {
        if (payoutTransferRepository == null || payoutTransferClaimWriter == null) {
            log.warn("Payout webhook dependencies unavailable: eventId={}", event.getEventId());
            return;
        }
        JsonNode root = parse(event.getRawPayload());
        JsonNode body = root.has("entityBody") && root.get("entityBody").isObject() ? root.get("entityBody") : root;
        JsonNode data = body.has("data") && body.get("data").isObject() ? body.get("data") : body;

        String providerTransferId = firstText(data, "id", "payoutId");
        String refPayoutId = firstText(data, "refPayoutId");

        SellerPayoutTransfer transfer = null;
        if (hasText(refPayoutId)) {
            transfer = payoutTransferRepository.findByIdempotencyKey(refPayoutId).orElse(null);
        }
        if (transfer == null && hasText(providerTransferId)) {
            transfer = payoutTransferRepository.findByProviderTransferId(providerTransferId).orElse(null);
        }
        if (transfer == null) {
            throw new IllegalStateException("Payout transfer not found for webhook event: " + event.getEventId());
        }

        // 본문은 누구나 만들 수 있는 신호일 뿐이다. 상태와 금액은 제공자에게 조회한 결과만 반영한다.
        SellerPayoutTransferGateway gateway = payoutTransferGatewayProvider.getIfAvailable();
        if (gateway == null || transfer.getProvider() == null
                || !transfer.getProvider().equalsIgnoreCase(gateway.providerName())) {
            throw new IllegalStateException("Payout provider is unavailable for webhook event: " + event.getEventId());
        }
        String lookupId = transfer.getProviderTransferId();
        if (!hasText(lookupId) && hasText(providerTransferId) && providerTransferId.matches("[A-Za-z0-9_-]+")) {
            // 송금 응답을 잃은 건은 이벤트의 ID로 찾아본다. 참조값이 다른 답은 게이트웨이와 observe가 거른다.
            lookupId = providerTransferId;
        }
        SellerPayoutTransferGateway.TransferResult result = gateway.getStatus(
                lookupId, transfer.getIdempotencyKey(), transfer.lookupDate());
        if (result == null || result.status() == null || result.status() == PayoutTransferStatus.UNKNOWN) {
            throw new IllegalStateException("Payout status is not confirmed by the provider: " + event.getEventId());
        }
        SellerPayoutTransfer updated = payoutTransferClaimWriter.observe(transfer.getTransferId(), result);
        if (updated.getStatus() == PayoutTransferStatus.UNKNOWN) {
            throw new IllegalStateException("Payout receipt does not match the transfer: " + event.getEventId());
        }
        if (notificationService != null && updated.getStatus() == PayoutTransferStatus.SUCCEEDED) {
            String sellerId = findSellerIdByPayout(updated.getPayoutId());
            if (hasText(sellerId)) {
                notificationService.notifySeller(
                        sellerId,
                        "PAYOUT_RELEASED",
                        "정산금 입금 완료",
                        "정산 건(" + updated.getPayoutId() + ") " + updated.getAmount() + " " + updated.getCurrency() + " 송금이 완료되었습니다.",
                        "SELLER_PAYOUT",
                        updated.getPayoutId(),
                        "payout-released-wh:" + updated.getPayoutId()
                );
            }
        }
    }

    private void processSellerChangedEvent(TossWebhookEvent event) {
        if (sellerProfileRepository == null) {
            log.warn("Seller webhook dependencies unavailable: eventId={}", event.getEventId());
            return;
        }
        JsonNode root = parse(event.getRawPayload());
        JsonNode body = root.has("entityBody") && root.get("entityBody").isObject() ? root.get("entityBody") : root;
        JsonNode data = body.has("data") && body.get("data").isObject() ? body.get("data") : body;

        String providerSellerId = firstText(data, "id", "sellerId");
        if (!hasText(providerSellerId)) {
            throw new IllegalStateException("Seller webhook missing id: " + event.getEventId());
        }
        String sellerId = sellerProfileRepository.findByProviderSellerId(providerSellerId)
                .map(SellerProfile::getSellerId)
                .orElseThrow(() -> new IllegalStateException("Seller profile not found for providerSellerId=" + providerSellerId));
        SellerOnboardingGateway gateway = onboardingGatewayProvider.getIfAvailable();
        SellerOnboardingGateway.SellerOnboardingResult result =
                gateway != null ? gateway.getSellerStatus(providerSellerId) : null;
        if (result == null || !result.statusConfirmed() || !providerSellerId.equals(result.providerSellerId())) {
            throw new IllegalStateException("Seller status is not confirmed by the provider: " + event.getEventId());
        }
        ProviderSellerStatus mapped = result.status();
        // 조회하는 사이 계좌가 다시 제출되면 셀러 ID가 비워진다. 계좌를 잠근 뒤 다시 읽어 이전 계좌를 되살리지 않는다.
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var account = sellerPayoutAccountRepository.findBySellerIdForUpdate(sellerId);
            SellerProfile seller = sellerProfileRepository.findByProviderSellerId(providerSellerId)
                    .orElseThrow(() -> new IllegalStateException("Seller profile not found for providerSellerId=" + providerSellerId));
            seller.setProviderSellerStatus(mapped);
            seller.setProviderSellerSyncedAt(LocalDateTime.now());
            sellerProfileRepository.save(seller);
            account.ifPresent(locked -> {
                locked.setProviderSellerStatus(mapped);
                sellerPayoutAccountRepository.save(locked);
            });
        });
        if (notificationService != null) {
            notificationService.notifySeller(
                    sellerId,
                    "SELLER_KYC_CHANGED",
                    "정산 셀러 KYC 상태 변경",
                    "토스페이먼츠 지급대행 셀러 심사 상태가 " + mapped.name() + " 로 변경되었습니다.",
                    "SELLER",
                    sellerId,
                    "seller-kyc:" + sellerId + ":" + mapped.name()
            );
        }
    }

    private String findSellerIdByPayout(String payoutId) {
        if (sellerPayoutRepository == null || !hasText(payoutId)) {
            return null;
        }
        return sellerPayoutRepository.findById(payoutId)
                .map(com.example.payment.domain.model.marketplace.SellerPayout::getSellerId)
                .orElse(null);
    }

    private String maybeDecryptWebhookPayload(String rawPayload) {
        if (!hasText(rawPayload)) {
            return "{}";
        }
        String trimmed = rawPayload.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        if (jweCodec != null && tossPayoutsProperties != null && tossPayoutsProperties.isV2JweConfigured()) {
            return jweCodec.decryptToJson(trimmed, tossPayoutsProperties.getSecurityKey());
        }
        return rawPayload;
    }

    private JsonNode parse(String rawPayload) {
        try {
            return objectMapper.readTree(rawPayload == null ? "{}" : rawPayload);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Toss webhook payload", e);
        }
    }

    private String dedupeKey(JsonNode root,
                             JsonNode data,
                             String eventType,
                             String paymentKey,
                             String orderId,
                             String paymentStatus,
                             String rawPayload) {
        String explicitEventId = firstText(root, "eventId", "webhookEventId");
        if (hasText(explicitEventId)) {
            return eventType + ":" + explicitEventId;
        }
        if ("payout.changed".equalsIgnoreCase(eventType) || "seller.changed".equalsIgnoreCase(eventType)) {
            String entityId = firstText(data, "id", "refPayoutId", "refSellerId");
            if (hasText(entityId)) {
                return eventType + ":" + entityId + ":" + defaultText(paymentStatus, "-");
            }
        }
        String providerEventId = firstText(root, "id");
        if (hasText(providerEventId)) {
            return eventType + ":" + providerEventId;
        }
        String transactionKey = firstText(data, "lastTransactionKey", "transactionKey", "cancelId");
        if (hasText(paymentKey) || hasText(orderId)) {
            String key = String.join(":",
                    eventType,
                    defaultText(paymentKey, "-"),
                    defaultText(orderId, "-"),
                    defaultText(paymentStatus, "-"),
                    defaultText(transactionKey, "-")
            );
            // 가상계좌는 입금 완료와 입금 대기를 오갈 수 있다. 발생 시각이 없으면 두 번째 입금 이벤트를 중복으로 버린다.
            String createdAt = firstText(root, "createdAt");
            return "DEPOSIT_CALLBACK".equals(eventType) && hasText(createdAt) ? key + ":" + createdAt : key;
        }
        return eventType + ":" + sha256(rawPayload);
    }

    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(defaultText(value, "").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to hash Toss webhook payload", e);
        }
    }

    private String firstText(JsonNode node, String... fields) {
        if (node == null) {
            return null;
        }
        for (String field : fields) {
            JsonNode value = node.get(field);
            // Jackson 3의 asString()은 객체·배열 노드에서 예외를 던진다. 예전처럼 빈 값으로 본다.
            if (value != null && !value.isNull() && value.isValueNode() && !value.asString("").isBlank()) {
                return value.asString("");
            }
        }
        return null;
    }

    private void increment(String name, String eventType) {
        meterRegistry.counter(name, "eventType", defaultText(eventType, "UNKNOWN")).increment();
    }

    private String defaultText(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    public record WebhookReceipt(String eventId, String dedupeKey, String processingStatus) {
    }
}
