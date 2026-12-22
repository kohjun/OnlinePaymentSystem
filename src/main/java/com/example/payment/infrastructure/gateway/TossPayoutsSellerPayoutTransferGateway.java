package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.PayoutBusinessCalendar;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Toss Payments v2 Payouts gateway adapter:
 * - POST /v2/payouts (JWE alg=dir, enc=A256GCM, TossPayments-api-security-mode: ENCRYPTION)
 * - GET /v2/payouts/{id}
 * - GET /v2/payouts?payoutDateGte=...&payoutDateLte=...&startingAfter=... (paged fallback lookup by refPayoutId when id unknown)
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
    private static final int MAX_REF_PAYOUT_ID_LENGTH = 50;
    private static final int MAX_TRANSACTION_DESCRIPTION_LENGTH = 7;
    private static final String SCHEDULED = "SCHEDULED";

    /**
     * 토스가 요청을 검증하다 거절해 지급을 만들지 않았다고 볼 수 있는 오류 코드.
     * 여기에 없는 코드와 DUPLICATE_PAYOUT_REQUEST는 이미 만든 송금이 있을 수 있어 조회로만 확인한다.
     */
    private static final Set<String> EXPLICIT_REJECTION_CODES = Set.of(
            "INVALID_PAYOUT_DATE",
            "EXCEEDED_PAYOUT_DATE",
            "INVALID_SELLER_INFO",
            "FORBIDDEN_SELLER_PAYOUT",
            "EXCEEDED_PAYOUT_BALANCE_AMOUNT"
    );

    private static final int LOOKUP_WINDOW_DAYS = 7;
    private static final int LOOKUP_PAGE_SIZE = 1000;
    private static final int MAX_LOOKUP_PAGES = 100;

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
    public boolean requiresRegisteredSeller() {
        return true;
    }

    @Override
    public TransferResult transfer(TransferRequest request) {
        if (request == null) {
            return TransferResult.notCreated(null, "PAYOUT_REQUEST_INVALID: request is required");
        }
        // 여기서 멈춘 요청은 토스에 닿지 않았으므로 원인을 고친 뒤 다시 보낼 수 있다.
        String violation = findContractViolation(request);
        if (violation != null) {
            return TransferResult.notCreated(request.idempotencyKey(), violation);
        }
        HttpEntity<String> entity;
        try {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("refPayoutId", request.idempotencyKey());
            item.put("destination", request.providerSellerId());
            item.put("scheduleType", request.scheduleType());
            if (SCHEDULED.equals(request.scheduleType())) {
                item.put("payoutDate", request.payoutDate().toString());
            }
            item.put("amount", Map.of("currency", request.currency(), "value", request.amount().toBigIntegerExact()));
            item.put("transactionDescription", request.transactionDescription());
            HttpHeaders headers = buildEncryptedHeaders();
            // 같은 정산을 다시 보내도 제공자가 새 송금으로 만들지 않게 한다.
            headers.set("Idempotency-Key", request.idempotencyKey());
            entity = new HttpEntity<>(jweCodec.encrypt(List.of(item), properties.getSecurityKey()), headers);
        } catch (RuntimeException e) {
            log.warn("Toss v2 payout request could not be built: payoutId={}, reason={}",
                    request.payoutId(), e.getClass().getSimpleName());
            return TransferResult.notCreated(request.idempotencyKey(), "PAYOUT_REQUEST_NOT_BUILT");
        }

        try {
            ResponseEntity<String> response = restTemplate.exchange(
                    payoutsUrl(), HttpMethod.POST, entity, String.class);
            return parsePayoutResult(response.getBody(), request.idempotencyKey(), null, request.accountRef());
        } catch (HttpStatusCodeException e) {
            return mapSubmitHttpFailure(e, request.idempotencyKey(), request.accountRef());
        } catch (RuntimeException e) {
            log.warn("Toss v2 payout transfer result unknown: payoutId={}, key={}, reason={}",
                    request.payoutId(), request.idempotencyKey(), maskSensitive(e.getMessage(), request.accountRef()));
            return TransferResult.unknown(maskSensitive(e.getMessage(), request.accountRef()));
        }
    }

    private String findContractViolation(TransferRequest request) {
        if (!isConfigured()) {
            return "TOSS_PAYOUTS_NOT_CONFIGURED: secretKey and 64-hex securityKey are required";
        }
        if (!hasText(request.idempotencyKey()) || request.idempotencyKey().length() > MAX_REF_PAYOUT_ID_LENGTH) {
            return "PAYOUT_REFERENCE_INVALID: refPayoutId must be 1-" + MAX_REF_PAYOUT_ID_LENGTH + " characters";
        }
        if (!hasText(request.providerSellerId())) {
            return "PAYOUT_DESTINATION_REQUIRED: registered Toss seller id is required";
        }
        if (!hasText(request.currency()) || request.amount() == null || request.amount().signum() <= 0
                || request.amount().stripTrailingZeros().scale() > 0) {
            return "PAYOUT_AMOUNT_INVALID: positive whole amount is required";
        }
        if (!hasText(request.transactionDescription())
                || request.transactionDescription().length() > MAX_TRANSACTION_DESCRIPTION_LENGTH) {
            return "PAYOUT_DESCRIPTION_INVALID: transactionDescription must be 1-"
                    + MAX_TRANSACTION_DESCRIPTION_LENGTH + " characters";
        }
        if (!SCHEDULED.equals(request.scheduleType()) && !"EXPRESS".equals(request.scheduleType())) {
            return "PAYOUT_SCHEDULE_INVALID: " + request.scheduleType();
        }
        if (SCHEDULED.equals(request.scheduleType()) && request.payoutDate() == null) {
            return "PAYOUT_DATE_REQUIRED: scheduled payout needs payoutDate";
        }
        return null;
    }

    private boolean isConfigured() {
        return properties != null && properties.isV2JweConfigured() && jweCodec != null && restTemplate != null;
    }

    private String payoutsUrl() {
        return stripTrailingSlash(properties.getBaseUrl()) + "/v2/payouts";
    }

    @Override
    public TransferResult getStatus(String providerTransferId, String idempotencyKey, LocalDate payoutDate) {
        if (!hasText(providerTransferId) && !hasText(idempotencyKey)) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, null, "providerTransferId or idempotencyKey is required");
        }
        if (!isConfigured()) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, providerTransferId, "TOSS_PAYOUTS_NOT_CONFIGURED");
        }
        try {
            if (hasText(providerTransferId)) {
                ResponseEntity<String> response = restTemplate.exchange(
                        payoutsUrl() + "/" + providerTransferId, HttpMethod.GET,
                        new HttpEntity<>(buildEncryptedHeaders()), String.class);
                return parsePayoutResult(response.getBody(), idempotencyKey, providerTransferId, null);
            }
            return findByReference(idempotencyKey, payoutDate);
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

    /**
     * 토스에는 refPayoutId 조회가 없어 지급일 주변의 요청을 끝 페이지까지 읽어 찾는다.
     * 중간에 멈추면 일치하는 항목이 있었더라도 중복 여부를 알 수 없으므로 결과를 정하지 않는다.
     */
    private TransferResult findByReference(String refPayoutId, LocalDate payoutDate) {
        LocalDate center = payoutDate != null ? payoutDate : LocalDate.now(PayoutBusinessCalendar.ZONE);
        String firstPage = payoutsUrl() + "?payoutDateGte=" + center.minusDays(LOOKUP_WINDOW_DAYS)
                + "&payoutDateLte=" + center.plusDays(LOOKUP_WINDOW_DAYS)
                + "&limit=" + LOOKUP_PAGE_SIZE;
        List<JsonNode> matches = new ArrayList<>();
        Set<String> readCursors = new HashSet<>();
        String cursor = null;
        for (int page = 0; page < MAX_LOOKUP_PAGES; page++) {
            ResponseEntity<String> response = restTemplate.exchange(
                    cursor == null ? firstPage : firstPage + "&startingAfter=" + cursor,
                    HttpMethod.GET, new HttpEntity<>(buildEncryptedHeaders()), String.class);
            PayoutPage current = parsePayoutPage(response.getBody());
            if (current == null) {
                return TransferResult.unknown("PAYOUT_LOOKUP_UNREADABLE");
            }
            for (JsonNode item : current.items()) {
                if (refPayoutId.equals(safeText(item, "refPayoutId"))) {
                    matches.add(item);
                }
            }
            if (!current.hasMore()) {
                return resolveMatches(matches, refPayoutId, current.endConfirmed());
            }
            cursor = current.nextCursor();
            if (cursor == null || !cursor.matches("[A-Za-z0-9._=-]+") || !readCursors.add(cursor)) {
                return TransferResult.unknown("PAYOUT_LOOKUP_INCOMPLETE");
            }
        }
        log.warn("Toss v2 payout lookup stopped before the last page: key={}, pages={}", refPayoutId, MAX_LOOKUP_PAGES);
        return TransferResult.unknown("PAYOUT_LOOKUP_INCOMPLETE");
    }

    private TransferResult resolveMatches(List<JsonNode> matches, String refPayoutId, boolean endConfirmed) {
        if (matches.isEmpty()) {
            return endConfirmed
                    ? TransferResult.absent("PAYOUT_NOT_FOUND_YET")
                    : TransferResult.unknown("PAYOUT_NOT_FOUND_YET");
        }
        if (matches.size() > 1) {
            return TransferResult.unknown("PAYOUT_LOOKUP_AMBIGUOUS");
        }
        return toVerifiedTransferResult(matches.get(0), refPayoutId, null, null);
    }

    /**
     * @param endConfirmed 응답이 마지막 페이지라고 명시했는지. 페이지 정보가 없는 답은 끝이라고 단정하지 않는다.
     */
    private record PayoutPage(List<JsonNode> items, boolean hasMore, String nextCursor, boolean endConfirmed) {
    }

    private PayoutPage parsePayoutPage(String rawBody) {
        if (!hasText(rawBody)) {
            return null;
        }
        JsonNode root = jweCodec.decryptEnvelope(rawBody, properties.getSecurityKey());
        if (root == null || root.isNull() || root.isMissingNode()) {
            return null;
        }
        JsonNode body = root.has("entityBody") ? root.get("entityBody") : root;
        JsonNode items = body.has("items") ? body.get("items") : body;
        if (!items.isArray()) {
            return null;
        }
        List<JsonNode> read = new ArrayList<>();
        items.forEach(read::add);
        // 페이지 정보는 목록과 같은 층이나 바깥 봉투에 온다.
        JsonNode paging = body.has("hasMore") || body.has("nextCursor") ? body : root;
        String nextCursor = safeText(paging, "nextCursor");
        boolean saysMore = paging.has("hasMore") ? paging.get("hasMore").asBoolean(true) : nextCursor != null;
        boolean saysEnd = !saysMore && (paging.has("hasMore") || paging.has("nextCursor"));
        return new PayoutPage(read, saysMore, nextCursor, saysEnd);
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
            case "FAILED", "CANCELED", "DELETED", "REJECTED" -> PayoutTransferStatus.FAILED;
            default -> PayoutTransferStatus.UNKNOWN;
        };
    }

    private TransferResult mapSubmitHttpFailure(HttpStatusCodeException e, String referenceKey, String accountRef) {
        SubmitError error = readSubmitError(e);
        String reason = maskSensitive(combineError(error.code(), error.message()), accountRef);
        // 4xx라고 모두 거절은 아니다. 중복 요청 오류는 이미 만든 송금이 있다는 뜻일 수 있다.
        if (e.getStatusCode().is4xxClientError() && EXPLICIT_REJECTION_CODES.contains(error.code())) {
            return TransferResult.notCreated(referenceKey, reason);
        }
        return TransferResult.unknown(reason);
    }

    private record SubmitError(String code, String message) {
    }

    private SubmitError readSubmitError(HttpStatusCodeException e) {
        String httpCode = "HTTP_" + e.getStatusCode().value();
        String raw = e.getResponseBodyAsString();
        try {
            JsonNode body = jweCodec.decryptError(raw, properties.getSecurityKey());
            return new SubmitError(defaultString(safeText(body, "code"), httpCode),
                    defaultString(safeText(body, "message"), e.getStatusText()));
        } catch (RuntimeException ignored) {
            return new SubmitError(httpCode, hasText(raw) ? raw : e.getStatusText());
        }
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
