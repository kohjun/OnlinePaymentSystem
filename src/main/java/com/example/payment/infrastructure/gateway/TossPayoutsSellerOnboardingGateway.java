package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.SellerOnboardingGateway;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Real Toss Payments v2 Seller Onboarding client (POST /v2/sellers, GET /v2/sellers/{id})
 * using JWE (alg=dir, enc=A256GCM) encryption with TossPayments-api-security-mode: ENCRYPTION.
 */
@Component
@ConditionalOnProperty(name = "app.payout.transfer.provider", havingValue = "TOSS_PAYOUTS")
@Slf4j
public class TossPayoutsSellerOnboardingGateway implements SellerOnboardingGateway {

    private static final String PROVIDER_NAME = "TOSS_PAYOUTS";
    private static final String SECURITY_MODE_HEADER = "TossPayments-api-security-mode";

    private final RestTemplate restTemplate;
    private final TossPayoutsProperties properties;
    private final TossPayoutJweCodec jweCodec;

    @Autowired
    public TossPayoutsSellerOnboardingGateway(
            RestTemplate payoutsRestTemplate,
            TossPayoutsProperties properties,
            TossPayoutJweCodec jweCodec
    ) {
        this.restTemplate = payoutsRestTemplate;
        this.properties = properties;
        this.jweCodec = jweCodec;
    }

    public TossPayoutsSellerOnboardingGateway(
            RestTemplate restTemplate,
            TossPayoutsProperties properties,
            ObjectMapper objectMapper
    ) {
        this(restTemplate, properties, new TossPayoutJweCodec(objectMapper));
    }

    @Override
    public boolean supports(String provider) {
        return PROVIDER_NAME.equalsIgnoreCase(provider);
    }

    @Override
    public SellerOnboardingResult registerSeller(SellerOnboardingRequest request) {
        if (properties == null || !properties.isV2JweConfigured()) {
            return new SellerOnboardingResult(false, PROVIDER_NAME, null,
                    request != null ? request.refSellerId() : null,
                    ProviderSellerStatus.UNREGISTERED,
                    "TOSS_PAYOUTS_NOT_CONFIGURED",
                    "Toss Payouts v2 secretKey and 64-hex securityKey are required");
        }
        Map<String, Object> body = buildSellerPayload(request);
        try {
            String encrypted = jweCodec.encrypt(body, properties.getSecurityKey());
            HttpHeaders headers = buildEncryptedHeaders();
            // 응답을 잃고 같은 계좌를 다시 등록해도 셀러가 두 번 만들어지지 않게 한다.
            headers.set("Idempotency-Key", "seller-register:" + request.refSellerId());
            HttpEntity<String> entity = new HttpEntity<>(encrypted, headers);
            String url = stripTrailingSlash(properties.getBaseUrl()) + "/v2/sellers";
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return parseSellerResponse(response.getBody(), request.refSellerId(), ProviderSellerStatus.APPROVAL_REQUIRED);
        } catch (HttpStatusCodeException e) {
            SellerOnboardingResult error = parseErrorResponse(
                    e.getResponseBodyAsString(), request.refSellerId(), "HTTP_" + e.getStatusCode().value());
            if (isReviewResult(e)) {
                return error;
            }
            // 서버 오류나 처리 중 응답은 심사 결과가 아니다. 미등록으로 두고 같은 참조값으로 다시 등록한다.
            return new SellerOnboardingResult(false, PROVIDER_NAME, null, request.refSellerId(),
                    ProviderSellerStatus.UNREGISTERED, error.errorCode(), error.errorMessage());
        } catch (RuntimeException e) {
            log.warn("Failed to register seller on Toss /v2/sellers: refSellerId={}, reason={}",
                    request.refSellerId(), e.getMessage());
            return new SellerOnboardingResult(false, PROVIDER_NAME, null, request.refSellerId(),
                    ProviderSellerStatus.UNREGISTERED, "TOSS_SELLER_API_ERROR", e.getMessage());
        }
    }

    @Override
    public SellerOnboardingResult getSellerStatus(String providerSellerId) {
        if (properties == null || !properties.isV2JweConfigured()) {
            return new SellerOnboardingResult(false, PROVIDER_NAME, providerSellerId, null,
                    ProviderSellerStatus.UNREGISTERED, "TOSS_PAYOUTS_NOT_CONFIGURED",
                    "Toss Payouts v2 credentials are not configured");
        }
        try {
            HttpEntity<Void> entity = new HttpEntity<>(buildEncryptedHeaders());
            String url = stripTrailingSlash(properties.getBaseUrl()) + "/v2/sellers/" + providerSellerId;
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
            SellerOnboardingResult found = parseSellerResponse(response.getBody(), null, ProviderSellerStatus.UNREGISTERED);
            // 다른 셀러의 답이거나 상태를 알 수 없는 답으로 저장된 심사 상태를 바꾸지 않는다.
            if (found.status() == ProviderSellerStatus.UNREGISTERED
                    || !providerSellerId.equals(found.providerSellerId())) {
                return new SellerOnboardingResult(false, PROVIDER_NAME, providerSellerId, null,
                        ProviderSellerStatus.UNREGISTERED, "TOSS_SELLER_STATUS_UNCONFIRMED",
                        "Toss seller lookup returned another seller or an unknown status");
            }
            return found;
        } catch (HttpStatusCodeException e) {
            // 조회 오류는 심사 결과가 아니다. REJECTED로 바꾸면 정상 셀러의 상태를 덮어쓴다.
            SellerOnboardingResult error = parseErrorResponse(
                    e.getResponseBodyAsString(), null, "HTTP_" + e.getStatusCode().value());
            return new SellerOnboardingResult(false, PROVIDER_NAME, providerSellerId, null,
                    ProviderSellerStatus.UNREGISTERED, error.errorCode(), error.errorMessage());
        } catch (RuntimeException e) {
            return new SellerOnboardingResult(false, PROVIDER_NAME, providerSellerId, null,
                    ProviderSellerStatus.UNREGISTERED, "TOSS_SELLER_STATUS_ERROR", e.getMessage());
        }
    }

    private static boolean isReviewResult(HttpStatusCodeException e) {
        int status = e.getStatusCode().value();
        return e.getStatusCode().is4xxClientError()
                && status != 401 && status != 403 && status != 408 && status != 409 && status != 422 && status != 429;
    }

    private Map<String, Object> buildSellerPayload(SellerOnboardingRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("refSellerId", request.refSellerId());
        payload.put("businessType", request.businessType().name());
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("bankCode", request.bankCode());
        account.put("accountNumber", request.accountNumber());
        account.put("holderName", request.holderName());
        payload.put("account", account);
        if (request.businessType().name().equals("INDIVIDUAL")) {
            Map<String, Object> individual = new LinkedHashMap<>();
            individual.put("name", hasText(request.legalName()) ? request.legalName() : request.holderName());
            if (hasText(request.email())) {
                individual.put("email", request.email());
            }
            if (hasText(request.phone())) {
                individual.put("phone", request.phone());
            }
            payload.put("individual", individual);
        } else {
            Map<String, Object> company = new LinkedHashMap<>();
            company.put("name", hasText(request.businessName()) ? request.businessName() : request.legalName());
            company.put("representativeName", hasText(request.legalName()) ? request.legalName() : request.holderName());
            company.put("businessRegistrationNumber", request.businessRegistrationNumber());
            if (hasText(request.email())) {
                company.put("email", request.email());
            }
            if (hasText(request.phone())) {
                company.put("phone", request.phone());
            }
            payload.put("company", company);
        }
        payload.put("metadata", Map.of("platformSellerId", request.sellerId()));
        return payload;
    }

    private SellerOnboardingResult parseSellerResponse(String rawBody, String fallbackRef,
                                                       ProviderSellerStatus unknownStatus) {
        JsonNode root = jweCodec.decryptEnvelope(rawBody, properties.getSecurityKey());
        JsonNode body = root.has("entityBody") ? root.get("entityBody") : root;
        String id = safeText(body, "id");
        String refSellerId = safeText(body, "refSellerId");
        if (refSellerId == null) {
            refSellerId = fallbackRef;
        }
        ProviderSellerStatus mappedStatus = mapSellerStatus(safeText(body, "status"));
        if (mappedStatus == ProviderSellerStatus.UNREGISTERED) {
            mappedStatus = unknownStatus;
        }
        return new SellerOnboardingResult(true, PROVIDER_NAME, id, refSellerId, mappedStatus, null, null);
    }

    private SellerOnboardingResult parseErrorResponse(String rawBody, String fallbackRef, String defaultCode) {
        String code = defaultCode;
        String message = "Toss seller onboarding failed";
        try {
            JsonNode body = jweCodec.decryptError(rawBody, properties.getSecurityKey());
            String parsedCode = safeText(body, "code");
            String parsedMessage = safeText(body, "message");
            if (parsedCode != null) {
                code = parsedCode;
            }
            if (parsedMessage != null) {
                message = parsedMessage;
            }
        } catch (RuntimeException ignored) {
            if (rawBody != null && !rawBody.isBlank()) {
                message = rawBody;
            }
        }
        return new SellerOnboardingResult(false, PROVIDER_NAME, null, fallbackRef,
                ProviderSellerStatus.REJECTED, code, message);
    }

    public static ProviderSellerStatus mapSellerStatus(String statusText) {
        if (statusText == null) {
            return ProviderSellerStatus.UNREGISTERED;
        }
        return switch (statusText.trim().toUpperCase()) {
            case "APPROVAL_REQUIRED" -> ProviderSellerStatus.APPROVAL_REQUIRED;
            case "PARTIALLY_APPROVED" -> ProviderSellerStatus.PARTIALLY_APPROVED;
            case "KYC_REQUIRED" -> ProviderSellerStatus.KYC_REQUIRED;
            case "APPROVED" -> ProviderSellerStatus.APPROVED;
            case "REJECTED", "CANCELED", "SUSPENDED" -> ProviderSellerStatus.REJECTED;
            default -> ProviderSellerStatus.UNREGISTERED;
        };
    }

    private HttpHeaders buildEncryptedHeaders() {
        HttpHeaders headers = new HttpHeaders();
        String basic = Base64.getEncoder().encodeToString((properties.getSecretKey() + ":").getBytes(StandardCharsets.UTF_8));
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
}
