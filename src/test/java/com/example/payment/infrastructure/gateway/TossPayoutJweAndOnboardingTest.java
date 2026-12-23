package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.SellerOnboardingGateway;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerBusinessType;
import com.nimbusds.jose.JWEObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TossPayoutJweAndOnboardingTest {

    private static final String TEST_HEX_KEY =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TossPayoutJweCodec jweCodec = new TossPayoutJweCodec(objectMapper);

    @Test
    void jweCodecEncryptsWithDirA256GcmHeadersAndDecryptsEnvelope() throws Exception {
        String compactJwe = jweCodec.encrypt(Map.of("hello", "world", "amount", 50000), TEST_HEX_KEY);
        JWEObject parsed = JWEObject.parse(compactJwe);
        assertEquals("dir", parsed.getHeader().getAlgorithm().getName());
        assertEquals("A256GCM", parsed.getHeader().getEncryptionMethod().getName());
        assertNotNull(parsed.getHeader().getCustomParam("iat"));
        assertNotNull(parsed.getHeader().getCustomParam("nonce"));

        JsonNode decrypted = jweCodec.decryptEnvelope(compactJwe, TEST_HEX_KEY);
        assertEquals("world", decrypted.get("hello").asString(""));
        assertEquals(50000, decrypted.get("amount").asInt());

        assertFalse(jweCodec.isValidSecurityKey("short"));
        assertThrows(IllegalArgumentException.class, () -> jweCodec.decodeHexKey("not-hex"));
        assertTrue(jweCodec.isValidSecurityKey(TossPayoutJweCodec.generateSandboxHexKey()));
    }

    @Test
    void onboardingGatewayRegistersBusinessAndIndividualSellersWithJweEncryption() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsProperties props = new TossPayoutsProperties();
        props.setSecretKey("test_sk_onboarding");
        props.setSecurityKey(TEST_HEX_KEY);
        props.setBaseUrl("https://api.tosspayments.com");

        TossPayoutsSellerOnboardingGateway gateway =
                new TossPayoutsSellerOnboardingGateway(restTemplate, props, objectMapper);
        assertTrue(gateway.supports("TOSS_PAYOUTS"));

        String responseJwe = jweCodec.encrypt(Map.of(
                "version", "2026-01-01",
                "entityType", "seller",
                "entityBody", Map.of(
                        "id", "ts_live_101",
                        "refSellerId", "ESSELLER101",
                        "status", "APPROVAL_REQUIRED"
                )
        ), TEST_HEX_KEY);

        server.expect(requestTo("https://api.tosspayments.com/v2/sellers"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", "seller-register:ESSELLER101"))
                .andExpect(header("TossPayments-api-security-mode", "ENCRYPTION"))
                .andExpect(header(HttpHeaders.CONTENT_TYPE, containsString("text/plain")))
                .andExpect(req -> {
                    JsonNode body = jweCodec.decryptEnvelope(req.getBody().toString(), TEST_HEX_KEY);
                    assertEquals("INDIVIDUAL_BUSINESS", body.get("businessType").asString(""));
                    assertEquals("1234567890", body.get("company").get("businessRegistrationNumber").asString(""));
                    assertEquals("088", body.get("account").get("bankCode").asString(""));
                })
                .andRespond(withSuccess(responseJwe, MediaType.TEXT_PLAIN));

        var created = gateway.registerSeller(new SellerOnboardingGateway.SellerOnboardingRequest(
                "SELLER-101",
                "ESSELLER101",
                SellerBusinessType.INDIVIDUAL_BUSINESS,
                "김대표",
                "에브리샵",
                "1234567890",
                "seller@example.com",
                "01012345678",
                "088",
                "110123456789",
                "김대표"
        ));
        assertTrue(created.success());
        assertEquals("ts_live_101", created.providerSellerId());
        assertEquals(ProviderSellerStatus.APPROVAL_REQUIRED, created.status());

        server.verify();
        server.reset();

        String statusJwe = jweCodec.encrypt(Map.of(
                "entityType", "seller",
                "entityBody", Map.of("id", "ts_live_101", "refSellerId", "ESSELLER101", "status", "APPROVED")
        ), TEST_HEX_KEY);

        server.expect(requestTo("https://api.tosspayments.com/v2/sellers/ts_live_101"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(statusJwe, MediaType.TEXT_PLAIN));

        var refreshed = gateway.getSellerStatus("ts_live_101");
        assertTrue(refreshed.success());
        assertEquals(ProviderSellerStatus.APPROVED, refreshed.status());
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 429, 500, 503})
    void sellerLookupHttpErrorIsNotAReviewResult(int status) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsProperties props = new TossPayoutsProperties();
        props.setSecretKey("test_sk_onboarding");
        props.setSecurityKey(TEST_HEX_KEY);
        TossPayoutsSellerOnboardingGateway gateway =
                new TossPayoutsSellerOnboardingGateway(restTemplate, props, objectMapper);
        server.expect(requestTo("https://api.tosspayments.com/v2/sellers/ts_live_101"))
                .andRespond(withStatus(HttpStatus.valueOf(status))
                        .contentType(MediaType.TEXT_PLAIN)
                        .body(jweCodec.encrypt(Map.of("version", "2022-11-16", "traceId", "trace-1",
                                "error", Map.of("code", "PROVIDER_ERROR", "message", "failed")), TEST_HEX_KEY)));

        var result = gateway.getSellerStatus("ts_live_101");

        assertFalse(result.success());
        assertFalse(result.statusConfirmed());
        assertEquals(ProviderSellerStatus.UNREGISTERED, result.status());
        assertEquals("ts_live_101", result.providerSellerId());
        assertEquals("PROVIDER_ERROR", result.errorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"id\":\"ts_live_101\"}", "{\"id\":\"ts_live_101\",\"status\":\"NEW_STATUS\"}",
            "{\"id\":\"ts_other\",\"status\":\"APPROVED\"}"})
    void sellerLookupWithoutAKnownStatusOfThatSellerIsNotConfirmed(String answer) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsProperties props = new TossPayoutsProperties();
        props.setSecretKey("test_sk_onboarding");
        props.setSecurityKey(TEST_HEX_KEY);
        TossPayoutsSellerOnboardingGateway gateway =
                new TossPayoutsSellerOnboardingGateway(restTemplate, props, objectMapper);
        server.expect(requestTo("https://api.tosspayments.com/v2/sellers/ts_live_101"))
                .andRespond(withSuccess(jweCodec.encrypt(objectMapper.readValue(answer, Map.class), TEST_HEX_KEY),
                        MediaType.TEXT_PLAIN));

        var result = gateway.getSellerStatus("ts_live_101");

        assertFalse(result.statusConfirmed());
        assertEquals(ProviderSellerStatus.UNREGISTERED, result.status());
        assertEquals("ts_live_101", result.providerSellerId());
    }

    @ParameterizedTest
    @CsvSource({"400,REJECTED", "401,UNREGISTERED", "403,UNREGISTERED", "408,UNREGISTERED", "409,UNREGISTERED",
            "422,UNREGISTERED", "429,UNREGISTERED", "500,UNREGISTERED", "503,UNREGISTERED"})
    void onlyAValidationErrorRejectsTheRegistration(int status, ProviderSellerStatus expected) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsProperties props = new TossPayoutsProperties();
        props.setSecretKey("test_sk_onboarding");
        props.setSecurityKey(TEST_HEX_KEY);
        server.expect(requestTo("https://api.tosspayments.com/v2/sellers"))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.TEXT_PLAIN)
                        .body(jweCodec.encrypt(Map.of("version", "2022-11-16", "traceId", "trace-1",
                                "error", Map.of("code", "PROVIDER_ERROR", "message", "failed")), TEST_HEX_KEY)));

        var result = new TossPayoutsSellerOnboardingGateway(restTemplate, props, objectMapper).registerSeller(
                new SellerOnboardingGateway.SellerOnboardingRequest("SELLER-101", "ESSELLER101",
                        SellerBusinessType.INDIVIDUAL, "김대표", "에브리샵", null, "seller@example.com",
                        "01012345678", "088", "110123456789", "김대표"));

        assertFalse(result.success());
        assertEquals(expected, result.status());
        assertEquals("ESSELLER101", result.refSellerId());
        assertEquals("PROVIDER_ERROR", result.errorCode());
    }
}
