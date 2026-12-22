package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.SellerPayoutTransferGateway;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TossPayoutsSellerPayoutTransferGatewayTest {

    private static final String TEST_HEX_KEY =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TossPayoutJweCodec jweCodec = new TossPayoutJweCodec(objectMapper);

    private TossPayoutsProperties configuredProps() {
        TossPayoutsProperties props = new TossPayoutsProperties();
        props.setSecretKey("test_sk_payout_1234");
        props.setSecurityKey(TEST_HEX_KEY);
        props.setBaseUrl("https://api.tosspayments.com");
        return props;
    }

    private String encryptEnvelope(Object entityBody) {
        return jweCodec.encrypt(Map.of("version", "2026-01-01", "entityType", "payout", "entityBody", entityBody), TEST_HEX_KEY);
    }

    @Test
    void providerNameMatchesConditionalPropertyAndContractStaysUnverifiedEvenWithJweKeys() {
        ConditionalOnProperty annotation =
                TossPayoutsSellerPayoutTransferGateway.class.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(annotation);
        TossPayoutsSellerPayoutTransferGateway unconfigured =
                new TossPayoutsSellerPayoutTransferGateway(null, null, null);
        assertEquals(annotation.havingValue(), unconfigured.providerName());
        assertFalse(unconfigured.providerContractVerified());

        TossPayoutsSellerPayoutTransferGateway missingSecurityKey =
                new TossPayoutsSellerPayoutTransferGateway(new RestTemplate(), objectMapper, new TossPayoutsProperties());
        assertFalse(missingSecurityKey.providerContractVerified());

        TossPayoutsSellerPayoutTransferGateway configured =
                new TossPayoutsSellerPayoutTransferGateway(new RestTemplate(), objectMapper, configuredProps());
        assertFalse(configured.providerContractVerified());
    }

    @Test
    void successfulEncryptedPayoutCompletedMapsToSucceededWithTransferId() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        String encryptedResponse = encryptEnvelope(Map.of(
                "items", List.of(Map.of(
                        "id", "tp_9001",
                        "refPayoutId", "seller-payout:PO-1",
                        "status", "COMPLETED",
                        "amount", Map.of("currency", "KRW", "value", 90000)
                ))
        ));

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("TossPayments-api-security-mode", "ENCRYPTION"))
                .andExpect(header("Idempotency-Key", "seller-payout:PO-1"))
                .andExpect(header(HttpHeaders.CONTENT_TYPE, containsString("text/plain")))
                .andExpect(req -> {
                    String jwe = req.getBody().toString();
                    JsonNode decoded = jweCodec.decryptEnvelope(jwe, TEST_HEX_KEY);
                    assertTrue(decoded.isArray());
                    assertEquals("seller-payout:PO-1", decoded.get(0).get("refPayoutId").asString(""));
                    assertEquals("ts_seller_1", decoded.get(0).get("destination").asString(""));
                })
                .andRespond(withSuccess(encryptedResponse, MediaType.TEXT_PLAIN));

        var result = gateway.transfer(new SellerPayoutTransferGateway.TransferRequest(
                "PO-1", "SELLER-1", "tok_acc", "ts_seller_1", "SCHEDULED",
                LocalDate.of(2026, 11, 20), "EverySale 정산", new BigDecimal("90000"), "KRW", "seller-payout:PO-1"));

        assertEquals(PayoutTransferStatus.SUCCEEDED, result.status());
        assertEquals("tp_9001", result.providerTransferId());
        assertEquals("seller-payout:PO-1", result.referenceKey());
        assertEquals(0, new BigDecimal("90000").compareTo(result.amount()));
        server.verify();
    }

    @Test
    void requestedOrInProgressResponseMapsToProcessingAndKeepsTransferId() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        String encryptedResponse = encryptEnvelope(List.of(Map.of(
                "id", "tp_9002",
                "refPayoutId", "seller-payout:PO-2",
                "status", "REQUESTED",
                "amount", Map.of("currency", "KRW", "value", 90000)
        )));

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(encryptedResponse, MediaType.TEXT_PLAIN));

        var result = gateway.transfer(new SellerPayoutTransferGateway.TransferRequest(
                "PO-2", "SELLER-1", "tok_acc", new BigDecimal("90000"), "KRW", "seller-payout:PO-2"));

        assertEquals(PayoutTransferStatus.PROCESSING, result.status());
        assertEquals("tp_9002", result.providerTransferId());
    }

    @Test
    void client4xxOnTransferMapsToFailedAndMasksAccountRefAndDigits() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        String encryptedErr = encryptEnvelope(Map.of(
                "code", "INVALID_BANK_ACCOUNT",
                "message", "계좌 tok_secret_acc_ref 번호 110123456789 오류가 발생했습니다."
        ));

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_PLAIN).body(encryptedErr));

        var result = gateway.transfer(new SellerPayoutTransferGateway.TransferRequest(
                "PO-3", "SELLER-1", "tok_secret_acc_ref", new BigDecimal("90000"), "KRW", "seller-payout:PO-3"));

        assertEquals(PayoutTransferStatus.FAILED, result.status());
        assertFalse(result.failureReason().contains("tok_secret_acc_ref"));
        assertFalse(result.failureReason().contains("110123456789"));
        assertTrue(result.failureReason().contains("INVALID_BANK_ACCOUNT"));
    }

    @Test
    void server5xx429AndSocketTimeoutMapToUnknownWithoutFailing() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        var req = new SellerPayoutTransferGateway.TransferRequest(
                "PO-4", "SELLER-1", "tok_acc", new BigDecimal("90000"), "KRW", "seller-payout:PO-4");
        assertEquals(PayoutTransferStatus.UNKNOWN, gateway.transfer(req).status());
        assertEquals(PayoutTransferStatus.UNKNOWN, gateway.transfer(req).status());

        ClientHttpRequestFactory timeoutFactory = (uri, method) -> {
            throw new RuntimeException(new SocketTimeoutException("read timed out"));
        };
        RestTemplate timeoutTemplate = new RestTemplate(timeoutFactory);
        TossPayoutsSellerPayoutTransferGateway timeoutGateway =
                new TossPayoutsSellerPayoutTransferGateway(timeoutTemplate, objectMapper, configuredProps());
        assertEquals(PayoutTransferStatus.UNKNOWN, timeoutGateway.transfer(req).status());
    }

    @Test
    void getStatusQueriesSinglePayoutOrDateWindowForIdempotencyKey() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts/tp_9001"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("TossPayments-api-security-mode", "ENCRYPTION"))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "id", "tp_9001",
                        "refPayoutId", "seller-payout:PO-1",
                        "status", "COMPLETED",
                        "amount", Map.of("currency", "KRW", "value", 90000)
                )), MediaType.TEXT_PLAIN));

        var byId = gateway.getStatus("tp_9001", "seller-payout:PO-1");
        assertEquals(PayoutTransferStatus.SUCCEEDED, byId.status());
        assertEquals("tp_9001", byId.providerTransferId());
        server.verify();
        server.reset();

        server.expect(request -> assertTrue(request.getURI().toString().contains("/v2/payouts?payoutDateGte=")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "items", List.of(
                                Map.of("id", "tp_other", "refPayoutId", "other", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 1000)),
                                Map.of("id", "tp_9002", "refPayoutId", "seller-payout:PO-2", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 90000))
                        )
                )), MediaType.TEXT_PLAIN));

        var byRef = gateway.getStatus(null, "seller-payout:PO-2");
        assertEquals(PayoutTransferStatus.SUCCEEDED, byRef.status());
        assertEquals("tp_9002", byRef.providerTransferId());
        server.verify();
    }

    @Test
    void getStatusWithNoKeysDoesNotCallRemote() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());
        assertEquals(PayoutTransferStatus.UNKNOWN, gateway.getStatus(null, null).status());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 409, 429, 500, 503})
    void lookupHttpErrorCannotTerminateRecovery(int status) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts/tp_9004"))
                .andRespond(withStatus(HttpStatus.valueOf(status)));

        var result = gateway.getStatus("tp_9004", "seller-payout:PO-4");
        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals("tp_9004", result.providerTransferId());
        assertEquals(status == 404 ? "PAYOUT_NOT_FOUND_YET" : "PAYOUT_LOOKUP_HTTP_" + status, result.failureReason());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null",
            "",
            "[]",
            "{}",
            "{\"id\":\"tp_9001\",\"status\":\"FAILED\"}",
            "{\"id\":\"tp_9001\",\"status\":\"COMPLETED\",\"refPayoutId\":\"other\",\"amount\":{\"currency\":\"KRW\",\"value\":90000}}"
    })
    void incompleteOrUnrelatedReceiptCannotStopRecovery(String body) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts/tp_9001"))
                .andRespond(withSuccess(body, MediaType.TEXT_PLAIN));

        var result = gateway.getStatus("tp_9001", "seller-payout:PO-1");
        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals("tp_9001", result.providerTransferId());
    }

    @Test
    void multipleMatchingReceiptsAreAmbiguousAndMismatchedProviderIdIsRejected() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(request -> assertTrue(request.getURI().toString().contains("/v2/payouts?payoutDateGte=")))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "items", List.of(
                                Map.of("id", "tp_a", "refPayoutId", "dup-key", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 1000)),
                                Map.of("id", "tp_b", "refPayoutId", "dup-key", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 1000))
                        )
                )), MediaType.TEXT_PLAIN));

        var dupResult = gateway.getStatus(null, "dup-key");
        assertEquals(PayoutTransferStatus.UNKNOWN, dupResult.status());
        assertEquals("PAYOUT_LOOKUP_AMBIGUOUS", dupResult.failureReason());
        server.verify();
        server.reset();

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts/tp_9001"))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "id", "tp_other",
                        "refPayoutId", "seller-payout:PO-1",
                        "status", "COMPLETED",
                        "amount", Map.of("currency", "KRW", "value", 90000)
                )), MediaType.TEXT_PLAIN));

        var mismatch = gateway.getStatus("tp_9001", "seller-payout:PO-1");
        assertEquals(PayoutTransferStatus.UNKNOWN, mismatch.status());
        assertEquals("tp_9001", mismatch.providerTransferId());
    }

    @Test
    void successWithoutProviderTransferIdRemainsUnknown() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "refPayoutId", "seller-payout:PO-1",
                        "status", "COMPLETED",
                        "amount", Map.of("currency", "KRW", "value", 90000)
                )), MediaType.TEXT_PLAIN));

        var result = gateway.transfer(new SellerPayoutTransferGateway.TransferRequest(
                "PO-1", "SELLER-1", "tok_acc", new BigDecimal("90000"), "KRW", "seller-payout:PO-1"));
        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertNull(result.providerTransferId());
    }
}
