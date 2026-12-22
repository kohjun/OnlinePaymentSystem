package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.SellerPayoutTransferGateway;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Toss Payments v2 Payouts gateway adapter:
 * - POST /v2/payouts (JWE alg=dir, enc=A256GCM, TossPayments-api-security-mode: ENCRYPTION)
 * - GET /v2/payouts/{id}
 * - GET /v2/payouts?payoutDateGte=...&payoutDateLte=... (fallback lookup by refPayoutId when id unknown)
 */
@Slf4j
@Component
@ConditionalOnProperty(
        name = "app.payout.transfer.provider",
        havingValue = TossPayoutsSellerPayoutTransferGateway.PROVIDER_NAME
)
public class TossPayoutsSellerPayoutTransferGateway implements SellerPayoutTransferGateway {

    static final String PROVIDER_NAME = "TOSS_PAYOUTS";
    private static final String SECURITY_MODE_HEADER = "TossPayments-api-security-mode";
    private static final int MAX_FAILURE_REASON_LENGTH = 1000;

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final TossPayoutsProperties properties;
    private final TossPayoutJweCodec jweCodec;

    @Autowired
    public TossPayoutsSellerPayoutTransferGateway(RestTemplate payoutsRestTemplate,
                                                  ObjectMapper objectMapper,
                                                  TossPayoutsProperties properties) {
        this.restTemplate = payoutsRestTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.jweCodec = objectMapper != null ? new TossPayoutJweCodec(objectMapper) : null;
    }

    @Override
    public String providerName() {
        return PROVIDER_NAME;
    }

    @Override
    public boolean providerContractVerified() {
        // 키가 있다고 계약이 확인된 것은 아니다. 토스 계약과 테스트 환경 증빙이 갖춰질 때까지 상용 지급을 막는다.
        // 남은 조건은 docs/payout-provider-contract.md의 '운영에서 켜기 전에 필요한 것'에 있다.
        return false;
    }

    @Override
    public TransferResult transfer(TransferRequest request) {
        if (request == null || !hasText(request.idempotencyKey())) {
            return new TransferResult(PayoutTransferStatus.FAILED, null, "idempotencyKey is required");
        }
        if (properties == null || !properties.isV2JweConfigured() || jweCodec == null || restTemplate == null) {
            return TransferResult.unknown("TOSS_PAYOUTS_NOT_CONFIGURED: secretKey and 64-hex securityKey are required");
        }
        if (!hasText(request.providerSellerId()) && !hasText(request.accountRef())) {
            return new TransferResult(PayoutTransferStatus.FAILED, null, "Seller destination reference is required");
        }

        String scheduleType = resolveScheduleType(request.scheduleType());
        LocalDate payoutDate = request.payoutDate() != null
                ? request.payoutDate()
                : LocalDate.now().plusDays(Math.max(0, properties.getPayoutLeadDays()));
        String destination = hasText(request.providerSellerId()) ? request.providerSellerId() : request.accountRef();
        String description = truncate(hasText(request.transactionDescription())
                ? request.transactionDescription()
                : "EverySale 정산", 100);

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("refPayoutId", request.idempotencyKey());
        item.put("destination", destination);
        item.put("scheduleType", scheduleType);
        item.put("payoutDate", payoutDate.toString());
        item.put("amount", Map.of("currency", request.currency(), "value", request.amount()));
        item.put("transactionDescription", description);

        try {
            String encrypted = jweCodec.encrypt(List.of(item), properties.getSecurityKey());
            HttpHeaders headers = buildEncryptedHeaders();
            // 같은 정산을 다시 보내도 제공자가 새 송금으로 만들지 않게 한다.
            headers.set("Idempotency-Key", request.idempotencyKey());
            HttpEntity<String> entity = new HttpEntity<>(encrypted, headers);
            String url = stripTrailingSlash(properties.getBaseUrl()) + "/v2/payouts";
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return parsePayoutResult(response.getBody(), request.idempotencyKey(), null, request.accountRef());
        } catch (HttpStatusCodeException e) {
            return mapSubmitHttpFailure(e, request.idempotencyKey(), request.accountRef());
        } catch (RuntimeException e) {
            log.warn("Toss v2 payout transfer result unknown: payoutId={}, key={}, reason={}",
                    request.payoutId(), request.idempotencyKey(), maskSensitive(e.getMessage(), request.accountRef()));
            return TransferResult.unknown(maskSensitive(e.getMessage(), request.accountRef()));
        }
    }

    @Override
    public TransferResult getStatus(String providerTransferId, String idempotencyKey) {
        if (!hasText(providerTransferId) && !hasText(idempotencyKey)) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, null, "providerTransferId or idempotencyKey is required");
        }
        if (properties == null || !properties.isV2JweConfigured() || jweCodec == null || restTemplate == null) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, providerTransferId, "TOSS_PAYOUTS_NOT_CONFIGURED");
        }
        try {
            if (hasText(providerTransferId)) {
                String url = stripTrailingSlash(properties.getBaseUrl()) + "/v2/payouts/" + providerTransferId;
                ResponseEntity<String> response = restTemplate.exchange(
                        url, HttpMethod.GET, new HttpEntity<>(buildEncryptedHeaders()), String.class);
                return parsePayoutResult(response.getBody(), idempotencyKey, providerTransferId, null);
            }
            LocalDate today = LocalDate.now();
            String url = stripTrailingSlash(properties.getBaseUrl())
                    + "/v2/payouts?payoutDateGte=" + today.minusDays(7)
                    + "&payoutDateLte=" + today.plusDays(14)
                    + "&limit=100";
            ResponseEntity<String> response = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(buildEncryptedHeaders()), String.class);
            return parsePayoutListLookup(response.getBody(), idempotencyKey);
        } catch (HttpStatusCodeException e) {
            // Lookups never downgrade an existing in-flight transfer to FAILED on HTTP error.
            int status = e.getStatusCode().value();
            return new TransferResult(PayoutTransferStatus.UNKNOWN, providerTransferId,
                    status == 404 ? "PAYOUT_NOT_FOUND_YET" : "PAYOUT_LOOKUP_HTTP_" + status);
        } catch (RuntimeException e) {
            log.warn("Toss v2 payout status lookup unknown: providerTransferId={}, key={}, reason={}",
                    providerTransferId, idempotencyKey, maskSensitive(e.getMessage(), null));
            return new TransferResult(PayoutTransferStatus.UNKNOWN, providerTransferId, maskSensitive(e.getMessage(), null));
        }
    }

    private TransferResult parsePayoutResult(
            String rawBody,
            String expectedRefPayoutId,
            String expectedProviderTransferId,
            String accountRef
    ) {
        if (!hasText(rawBody)) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId, "Empty Toss v2 payout response");
        }
        JsonNode root;
        try {
            root = jweCodec.decryptEnvelope(rawBody, properties.getSecurityKey());
        } catch (RuntimeException e) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId,
                    maskSensitive(e.getMessage(), accountRef));
        }
        if (root == null || root.isNull() || root.isMissingNode()) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId, "Empty Toss v2 payout response");
        }
        JsonNode body = root.has("entityBody") ? root.get("entityBody") : root;
        JsonNode item = selectPayoutNode(body, expectedRefPayoutId);
        if (item == null || item.isMissingNode() || item.isNull() || !item.isObject()) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId, "Unmatched Toss v2 payout response");
        }
        return toVerifiedTransferResult(item, expectedRefPayoutId, expectedProviderTransferId, accountRef);
    }

    private TransferResult parsePayoutListLookup(String rawBody, String expectedRefPayoutId) {
        if (!hasText(rawBody)) {
            return TransferResult.unknown("PAYOUT_NOT_FOUND_YET");
        }
        JsonNode root;
        try {
            root = jweCodec.decryptEnvelope(rawBody, properties.getSecurityKey());
        } catch (RuntimeException e) {
            return TransferResult.unknown(maskSensitive(e.getMessage(), null));
        }
        if (root == null || root.isNull() || root.isMissingNode()) {
            return TransferResult.unknown("PAYOUT_NOT_FOUND_YET");
        }
        JsonNode body = root.has("entityBody") ? root.get("entityBody") : root;
        JsonNode items = body.has("items") ? body.get("items") : body;
        if (!items.isArray()) {
            return TransferResult.unknown("PAYOUT_NOT_FOUND_YET");
        }
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode item : items) {
            if (expectedRefPayoutId.equals(safeText(item, "refPayoutId"))) {
                matches.add(item);
            }
        }
        if (matches.isEmpty()) {
            return TransferResult.unknown("PAYOUT_NOT_FOUND_YET");
        }
        if (matches.size() > 1) {
            return TransferResult.unknown("PAYOUT_LOOKUP_AMBIGUOUS");
        }
        return toVerifiedTransferResult(matches.get(0), expectedRefPayoutId, null, null);
    }

    private JsonNode selectPayoutNode(JsonNode body, String expectedRefPayoutId) {
        if (body.has("items") && body.get("items").isArray()) {
            JsonNode items = body.get("items");
            for (JsonNode item : items) {
                if (expectedRefPayoutId != null && expectedRefPayoutId.equals(safeText(item, "refPayoutId"))) {
                    return item;
                }
            }
            return items.isEmpty() ? null : items.get(0);
        }
        if (body.isArray()) {
            for (JsonNode item : body) {
                if (expectedRefPayoutId != null && expectedRefPayoutId.equals(safeText(item, "refPayoutId"))) {
                    return item;
                }
            }
            return body.isEmpty() ? null : body.get(0);
        }
        return body;
    }

    private TransferResult toVerifiedTransferResult(
            JsonNode node,
            String expectedRefPayoutId,
            String expectedProviderTransferId,
            String accountRef
    ) {
        String id = safeText(node, "id");
        String refPayoutId = safeText(node, "refPayoutId");
        String statusText = defaultString(safeText(node, "status"), "");
        JsonNode amountNode = node.get("amount");
        BigDecimal amount = (amountNode != null && amountNode.isObject() && amountNode.hasNonNull("value")
                && amountNode.get("value").isNumber())
                ? amountNode.get("value").decimalValue()
                : null;
        String currency = amountNode != null && amountNode.isObject() ? safeText(amountNode, "currency") : null;
        JsonNode errorNode = node.get("error");
        String errorCode = errorNode != null && errorNode.isObject() ? safeText(errorNode, "code") : null;
        String errorMessage = errorNode != null && errorNode.isObject() ? safeText(errorNode, "message") : null;
        String reason = maskSensitive(combineError(errorCode, errorMessage), accountRef);

        if (!hasText(id)) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId,
                    defaultString(reason, "PAYOUT_MISSING_PROVIDER_ID"));
        }
        if (hasText(expectedProviderTransferId) && !expectedProviderTransferId.equals(id)) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId, "PAYOUT_PROVIDER_ID_MISMATCH");
        }
        if (hasText(expectedRefPayoutId) && hasText(refPayoutId) && !expectedRefPayoutId.equals(refPayoutId)) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, expectedProviderTransferId, "PAYOUT_REFERENCE_MISMATCH");
        }

        PayoutTransferStatus mappedStatus = mapTossPayoutStatus(statusText);
        if (mappedStatus != PayoutTransferStatus.UNKNOWN
                && (amount == null || !hasText(currency) || !hasText(refPayoutId)
                || (hasText(expectedRefPayoutId) && !expectedRefPayoutId.equals(refPayoutId)))) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN,
                    hasText(expectedProviderTransferId) ? expectedProviderTransferId : id,
                    "PAYOUT_RECEIPT_INCOMPLETE");
        }
        return new TransferResult(mappedStatus, id, reason, refPayoutId, amount, currency);
    }

    public static PayoutTransferStatus mapTossPayoutStatus(String tossStatus) {
        if (tossStatus == null) {
            return PayoutTransferStatus.UNKNOWN;
        }
        return switch (tossStatus.trim().toUpperCase()) {
            case "COMPLETED" -> PayoutTransferStatus.SUCCEEDED;
            case "REQUESTED", "IN_PROGRESS" -> PayoutTransferStatus.PROCESSING;
            case "FAILED", "CANCELED" -> PayoutTransferStatus.FAILED;
            default -> PayoutTransferStatus.UNKNOWN;
        };
    }

    private TransferResult mapSubmitHttpFailure(HttpStatusCodeException e, String referenceKey, String accountRef) {
        String combined = extractMaskedHttpReason(e, accountRef);
        int status = e.getStatusCode().value();
        if (e.getStatusCode().is4xxClientError() && status != 408 && status != 409 && status != 429) {
            return new TransferResult(PayoutTransferStatus.FAILED, null, combined, referenceKey, null, null);
        }
        return new TransferResult(PayoutTransferStatus.UNKNOWN, null, combined, referenceKey, null, null);
    }

    private String extractMaskedHttpReason(HttpStatusCodeException e, String accountRef) {
        String errorCode = "HTTP_" + e.getStatusCode().value();
        String errorMessage = e.getStatusText();
        try {
            JsonNode root = jweCodec.decryptEnvelope(e.getResponseBodyAsString(), properties.getSecurityKey());
            JsonNode body = root.has("entityBody") ? root.get("entityBody") : root;
            errorCode = defaultString(safeText(body, "code"), errorCode);
            errorMessage = defaultString(safeText(body, "message"), errorMessage);
        } catch (RuntimeException ignored) {
            if (hasText(e.getResponseBodyAsString())) {
                errorMessage = e.getResponseBodyAsString();
            }
        }
        return maskSensitive(combineError(errorCode, errorMessage), accountRef);
    }

    private String maskSensitive(String value, String accountRef) {
        if (!hasText(value)) {
            return value;
        }
        String sanitized = value;
        if (hasText(accountRef)) {
            sanitized = sanitized.replace(accountRef, "[REDACTED_ACCOUNT]");
        }
        sanitized = sanitized.replaceAll("\\d{6,}", "[REDACTED_NUMBER]");
        return truncate(sanitized, MAX_FAILURE_REASON_LENGTH);
    }

    private String resolveScheduleType(String candidate) {
        if ("EXPRESS".equalsIgnoreCase(candidate) && properties.isExpressEnabled()) {
            return "EXPRESS";
        }
        if ("EXPRESS".equalsIgnoreCase(properties.getDefaultScheduleType()) && properties.isExpressEnabled()) {
            return "EXPRESS";
        }
        return "SCHEDULED";
    }

    private HttpHeaders buildEncryptedHeaders() {
        HttpHeaders headers = new HttpHeaders();
        String basic = Base64.getEncoder()
                .encodeToString((properties.getSecretKey() + ":").getBytes(StandardCharsets.UTF_8));
        headers.set(HttpHeaders.AUTHORIZATION, "Basic " + basic);
        headers.setContentType(new MediaType("text", "plain", StandardCharsets.UTF_8));
        headers.set(SECURITY_MODE_HEADER, "ENCRYPTION");
        return headers;
    }

    private String stripTrailingSlash(String baseUrl) {
        if (baseUrl == null) {
            return "https://api.tosspayments.com";
        }
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private String combineError(String code, String message) {
        if (hasText(code) && hasText(message)) {
            return code + ": " + message;
        }
        return hasText(code) ? code : message;
    }

    private String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }

    private boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private String safeText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (!value.isValueNode()) {
            return null;
        }
        String text = value.asString("");
        return text.isBlank() ? null : text;
    }

    private String defaultString(String s, String fallback) {
        return s != null ? s : fallback;
    }
}
