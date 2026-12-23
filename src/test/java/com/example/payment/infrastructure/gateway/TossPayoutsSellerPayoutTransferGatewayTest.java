package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.PayoutSubmissionPolicy;
import com.example.payment.application.service.SellerPayoutTransferGateway;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TossPayoutsSellerPayoutTransferGatewayTest {

    private static final String TEST_HEX_KEY =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    private static final LocalDate PAYOUT_DATE = LocalDate.of(2026, 11, 20);
    private static final String FIRST_PAGE = "https://api.tosspayments.com/v2/payouts"
            + "?payoutDateGte=2026-11-13&payoutDateLte=2026-11-27&limit=1000";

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
                    assertEquals("2026-11-20", decoded.get(0).get("payoutDate").asString(""));
                    assertEquals("에브리세일정산", decoded.get(0).get("transactionDescription").asString(""));
                    assertTrue(decoded.get(0).get("amount").get("value").isIntegralNumber());
                    assertEquals(90000, decoded.get(0).get("amount").get("value").asInt());
                })
                .andRespond(withSuccess(encryptedResponse, MediaType.TEXT_PLAIN));

        var result = gateway.transfer(request("PO-1", "tok_acc"));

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

        var result = gateway.transfer(request("PO-2", "tok_acc"));

        assertEquals(PayoutTransferStatus.PROCESSING, result.status());
        assertEquals("tp_9002", result.providerTransferId());
    }

    @Test
    void unlisted4xxStaysUnknownAndMasksAccountRefAndDigits() {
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

        var result = gateway.transfer(request("PO-3", "tok_secret_acc_ref"));

        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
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

        var req = request("PO-4", "tok_acc");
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

        var byId = gateway.getStatus("tp_9001", "seller-payout:PO-1", PAYOUT_DATE);
        assertEquals(PayoutTransferStatus.SUCCEEDED, byId.status());
        assertEquals("tp_9001", byId.providerTransferId());
        server.verify();
        server.reset();

        server.expect(requestTo(FIRST_PAGE))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "items", List.of(
                                Map.of("id", "tp_other", "refPayoutId", "other", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 1000)),
                                Map.of("id", "tp_9002", "refPayoutId", "seller-payout:PO-2", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 90000))
                        )
                )), MediaType.TEXT_PLAIN));

        var byRef = gateway.getStatus(null, "seller-payout:PO-2", PAYOUT_DATE);
        assertEquals(PayoutTransferStatus.SUCCEEDED, byRef.status());
        assertEquals("tp_9002", byRef.providerTransferId());
        server.verify();
    }

    @Test
    void getStatusWithNoKeysDoesNotCallRemote() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());
        assertEquals(PayoutTransferStatus.UNKNOWN, gateway.getStatus(null, null, null).status());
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

        var result = gateway.getStatus("tp_9004", "seller-payout:PO-4", PAYOUT_DATE);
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

        var result = gateway.getStatus("tp_9001", "seller-payout:PO-1", PAYOUT_DATE);
        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals("tp_9001", result.providerTransferId());
    }

    @Test
    void multipleMatchingReceiptsAreAmbiguousAndMismatchedProviderIdIsRejected() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPayoutsSellerPayoutTransferGateway gateway =
                new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        server.expect(requestTo(FIRST_PAGE))
                .andRespond(withSuccess(encryptEnvelope(Map.of(
                        "items", List.of(
                                Map.of("id", "tp_a", "refPayoutId", "dup-key", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 1000)),
                                Map.of("id", "tp_b", "refPayoutId", "dup-key", "status", "COMPLETED",
                                        "amount", Map.of("currency", "KRW", "value", 1000))
                        )
                )), MediaType.TEXT_PLAIN));

        var dupResult = gateway.getStatus(null, "dup-key", PAYOUT_DATE);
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

        var mismatch = gateway.getStatus("tp_9001", "seller-payout:PO-1", PAYOUT_DATE);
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

        var result = gateway.transfer(request("PO-1", "tok_acc"));
        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertNull(result.providerTransferId());
    }

    @ParameterizedTest
    @CsvSource({"400,INVALID_PAYOUT_DATE", "400,INVALID_SELLER_INFO", "403,FORBIDDEN_SELLER_PAYOUT",
            "400,EXCEEDED_PAYOUT_BALANCE_AMOUNT", "400,EXCEEDED_PAYOUT_DATE"})
    void explicitRejectionProvesThatNoPayoutWasCreated(int status, String code) {
        var result = submitAnsweredWith(status, code);

        assertEquals(PayoutTransferStatus.FAILED, result.status());
        assertEquals(SellerPayoutTransferGateway.Proof.NOT_CREATED, result.proof());
        assertEquals("seller-payout:PO-1", result.referenceKey());
        assertTrue(result.failureReason().startsWith(code));
    }

    @ParameterizedTest
    @CsvSource({"400,DUPLICATE_PAYOUT_REQUEST", "409,IDEMPOTENT_REQUEST_PROCESSING", "422,IDEMPOTENCY_BODY_MISMATCH",
            "401,UNAUTHORIZED_KEY", "400,SOME_NEW_CODE", "500,INVALID_PAYOUT_DATE"})
    void ambiguousErrorLeavesTheTransferForLookup(int status, String code) {
        var result = submitAnsweredWith(status, code);

        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals(SellerPayoutTransferGateway.Proof.NONE, result.proof());
        assertNull(result.providerTransferId());
    }

    static Stream<Arguments> requestsTossWouldRefuse() {
        return Stream.of(
                Arguments.of("PAYOUT_DESTINATION_REQUIRED", request(null, "SCHEDULED", PAYOUT_DATE, "정산", "90000", "ref")),
                Arguments.of("PAYOUT_DESCRIPTION_INVALID", request("ts_1", "SCHEDULED", PAYOUT_DATE, "EverySale 정산", "90000", "ref")),
                Arguments.of("PAYOUT_DATE_REQUIRED", request("ts_1", "SCHEDULED", null, "정산", "90000", "ref")),
                Arguments.of("PAYOUT_SCHEDULE_INVALID", request("ts_1", "LATER", PAYOUT_DATE, "정산", "90000", "ref")),
                Arguments.of("PAYOUT_AMOUNT_INVALID", request("ts_1", "SCHEDULED", PAYOUT_DATE, "정산", "90000.50", "ref")),
                Arguments.of("PAYOUT_AMOUNT_INVALID", request("ts_1", "SCHEDULED", PAYOUT_DATE, "정산", "0", "ref")),
                Arguments.of("PAYOUT_REFERENCE_INVALID", request("ts_1", "SCHEDULED", PAYOUT_DATE, "정산", "90000", "r".repeat(51))));
    }

    @ParameterizedTest
    @MethodSource("requestsTossWouldRefuse")
    void requestOutsideTheContractIsNeverSent(String code, SellerPayoutTransferGateway.TransferRequest request) {
        RestTemplate restTemplate = mock(RestTemplate.class);
        var gateway = new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());

        var result = gateway.transfer(request);

        assertEquals(PayoutTransferStatus.FAILED, result.status());
        assertEquals(SellerPayoutTransferGateway.Proof.NOT_CREATED, result.proof());
        assertTrue(result.failureReason().startsWith(code), result.failureReason());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void expressPayoutIsSentWithoutAPayoutDate() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        var gateway = new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());
        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andExpect(req -> {
                    JsonNode item = jweCodec.decryptEnvelope(req.getBody().toString(), TEST_HEX_KEY).get(0);
                    assertEquals("EXPRESS", item.get("scheduleType").asString(""));
                    assertFalse(item.has("payoutDate"));
                })
                .andRespond(withSuccess(encryptEnvelope(Map.of("items", List.of(payout("tp_1", "ref", "REQUESTED")))),
                        MediaType.TEXT_PLAIN));

        var result = gateway.transfer(request("ts_1", "EXPRESS", PAYOUT_DATE, "정산", "90000", "ref"));

        assertEquals(PayoutTransferStatus.PROCESSING, result.status());
        server.verify();
    }

    @Test
    void rangeLookupReadsEveryPageBeforeAnswering() {
        var result = lookup("seller-payout:PO-1",
                page(true, "tp_2", payout("tp_1", "other-1", "COMPLETED"), payout("tp_2", "seller-payout:PO-1", "COMPLETED")),
                page(true, "tp_3", payout("tp_3", "other-2", "COMPLETED")),
                page(false, null, payout("tp_4", "other-3", "COMPLETED")));

        assertEquals(PayoutTransferStatus.SUCCEEDED, result.status());
        assertEquals("tp_2", result.providerTransferId());
    }

    @Test
    void duplicateReferenceOnALaterPageIsAmbiguous() {
        var result = lookup("seller-payout:PO-1",
                page(true, "tp_1", payout("tp_1", "seller-payout:PO-1", "FAILED")),
                page(false, null, payout("tp_2", "seller-payout:PO-1", "COMPLETED")));

        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals("PAYOUT_LOOKUP_AMBIGUOUS", result.failureReason());
    }

    @Test
    void absenceIsProvenOnlyByAnExplicitLastPage() {
        var complete = lookup("seller-payout:PO-1",
                page(true, "tp_1", payout("tp_1", "other", "COMPLETED")), page(false, null));
        assertEquals(PayoutTransferStatus.UNKNOWN, complete.status());
        assertEquals(SellerPayoutTransferGateway.Proof.ABSENT, complete.proof());

        var withoutPageInfo = lookup("seller-payout:PO-1", Map.of("items", List.of()));
        assertEquals(PayoutTransferStatus.UNKNOWN, withoutPageInfo.status());
        assertEquals(SellerPayoutTransferGateway.Proof.NONE, withoutPageInfo.proof());
    }

    static Stream<Arguments> unfinishedLookups() {
        var match = payout("tp_1", "seller-payout:PO-1", "COMPLETED");
        return Stream.of(
                Arguments.of("커서 없음", new Object[]{page(true, null, match)}),
                Arguments.of("주소를 바꾸는 커서", new Object[]{page(true, "tp_1&payoutDateGte=2020-01-01", match)}),
                Arguments.of("되풀이되는 커서", new Object[]{page(true, "tp_1", match), page(true, "tp_1", match)}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unfinishedLookups")
    void lookupThatCannotReachTheLastPageDecidesNothing(String name, Object[] pages) {
        var result = lookup("seller-payout:PO-1", pages);

        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals(SellerPayoutTransferGateway.Proof.NONE, result.proof());
        assertEquals("PAYOUT_LOOKUP_INCOMPLETE", result.failureReason());
    }

    @Test
    void errorOnALaterPageDiscardsTheMatchAlreadySeen() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        var gateway = new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps());
        server.expect(requestTo(FIRST_PAGE)).andRespond(withSuccess(encryptEnvelope(
                page(true, "tp_1", payout("tp_1", "seller-payout:PO-1", "COMPLETED"))), MediaType.TEXT_PLAIN));
        server.expect(requestTo(FIRST_PAGE + "&startingAfter=tp_1"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        var result = gateway.getStatus(null, "seller-payout:PO-1", PAYOUT_DATE);

        assertEquals(PayoutTransferStatus.UNKNOWN, result.status());
        assertEquals("PAYOUT_LOOKUP_HTTP_503", result.failureReason());
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED,SUCCEEDED", "REQUESTED,PROCESSING", "IN_PROGRESS,PROCESSING", "FAILED,FAILED",
            "CANCELED,FAILED", "DELETED,FAILED", "REJECTED,FAILED", "NEW_STATUS,UNKNOWN"})
    void everyDocumentedPayoutStatusIsMapped(String tossStatus, PayoutTransferStatus expected) {
        assertEquals(expected, TossPayoutsSellerPayoutTransferGateway.mapTossPayoutStatus(tossStatus));
        assertEquals(PayoutTransferStatus.UNKNOWN, TossPayoutsSellerPayoutTransferGateway.mapTossPayoutStatus(null));
    }

    private SellerPayoutTransferGateway.TransferResult submitAnsweredWith(int status, String code) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("https://api.tosspayments.com/v2/payouts"))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.TEXT_PLAIN)
                        .body(new TossPayoutJweCodec(objectMapper).encrypt(Map.of("version", "2022-11-16",
                                "traceId", "trace-1", "error", Map.of("code", code, "message", "거절")),
                                configuredProps().getSecurityKey())));
        return new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps())
                .transfer(request("PO-1", "tok_acc"));
    }

    private SellerPayoutTransferGateway.TransferResult lookup(String reference, Object... pages) {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        String url = FIRST_PAGE;
        for (Object page : pages) {
            server.expect(requestTo(url)).andExpect(method(HttpMethod.GET))
                    .andRespond(withSuccess(encryptEnvelope(page), MediaType.TEXT_PLAIN));
            url = FIRST_PAGE + "&startingAfter=" + ((Map<?, ?>) page).get("nextCursor");
        }
        var result = new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, configuredProps())
                .getStatus(null, reference, PAYOUT_DATE);
        server.verify();
        return result;
    }

    private static Map<String, Object> page(boolean hasMore, String nextCursor, Object... items) {
        Map<String, Object> page = new HashMap<>();
        page.put("hasMore", hasMore);
        page.put("nextCursor", nextCursor);
        page.put("items", List.of(items));
        return page;
    }

    private static Map<String, Object> payout(String id, String reference, String status) {
        return Map.of("id", id, "refPayoutId", reference, "status", status,
                "amount", Map.of("currency", "KRW", "value", 90000));
    }

    private static SellerPayoutTransferGateway.TransferRequest request(String payoutId, String accountRef) {
        return new SellerPayoutTransferGateway.TransferRequest(payoutId, "SELLER-1", accountRef, "ts_seller_1",
                "SCHEDULED", PAYOUT_DATE, PayoutSubmissionPolicy.TRANSACTION_DESCRIPTION,
                new BigDecimal("90000.00"), "KRW", "seller-payout:" + payoutId);
    }

    private static SellerPayoutTransferGateway.TransferRequest request(String destination, String scheduleType,
                                                                       LocalDate date, String description,
                                                                       String amount, String reference) {
        return new SellerPayoutTransferGateway.TransferRequest("PO-1", "SELLER-1", "tok_acc", destination,
                scheduleType, date, description, new BigDecimal(amount), "KRW", reference);
    }
}
