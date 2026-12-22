package com.example.payment.application.service;

import com.example.payment.domain.entity.TossWebhookEvent;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.repository.MarketplaceOrderRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.SellerPayoutAccountRepository;
import com.example.payment.domain.repository.SellerPayoutRepository;
import com.example.payment.domain.repository.SellerPayoutTransferRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.domain.repository.TossWebhookEventRepository;
import com.example.payment.infrastructure.gateway.TossPayoutJweCodec;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import com.example.payment.infrastructure.gateway.TossPayoutsSandboxGateway;
import com.example.payment.infrastructure.gateway.TossPayoutsSellerOnboardingGateway;
import com.example.payment.infrastructure.gateway.TossPayoutsSellerPayoutTransferGateway;
import com.example.payment.infrastructure.gateway.TossPaymentsGateway;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 지급대행 웹훅 본문이 아니라 제공자 조회 결과만 장부에 반영되는지 실제 게이트웨이와 claim writer로 확인한다. */
class TossSettlementWebhookTest {

    private static final String KEY = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
    private static final String REF = "seller-payout:PO-1";
    private static final String BASE = "https://api.tosspayments.com";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TossPayoutJweCodec jweCodec = new TossPayoutJweCodec(objectMapper);
    private final RestTemplate restTemplate = new RestTemplate();
    private final MockRestServiceServer toss = MockRestServiceServer.createServer(restTemplate);

    private final TossWebhookEventRepository events = mock(TossWebhookEventRepository.class);
    private final SellerPayoutTransferRepository transfers = mock(SellerPayoutTransferRepository.class);
    private final SellerPayoutRepository payouts = mock(SellerPayoutRepository.class);
    private final SellerProfileRepository sellers = mock(SellerProfileRepository.class);
    private final SellerPayoutAccountRepository accounts = mock(SellerPayoutAccountRepository.class);
    private final MarketplaceNotificationService notifications = mock(MarketplaceNotificationService.class);
    private final TossPayoutsProperties properties = new TossPayoutsProperties();

    private final SellerPayout payout = SellerPayout.builder().payoutId("PO-1").sellerId("SELLER-1")
            .status(SellerPayoutStatus.READY_FOR_RELEASE).build();
    private final SellerPayoutTransfer transfer = SellerPayoutTransfer.builder().transferId("PTR-1").payoutId("PO-1")
            .idempotencyKey(REF).provider("TOSS_PAYOUTS").amount(new BigDecimal("13591.00")).currency("KRW")
            .status(PayoutTransferStatus.PROCESSING).build();
    private final SellerProfile seller = SellerProfile.builder().sellerId("SELLER-1").providerSellerId("ts_1")
            .providerSellerStatus(ProviderSellerStatus.APPROVED).build();
    private final SellerPayoutAccount account = SellerPayoutAccount.builder().payoutAccountId("PACCT-1")
            .sellerId("SELLER-1").providerSellerId("ts_1").providerSellerStatus(ProviderSellerStatus.APPROVED).build();

    @BeforeEach
    void setUp() {
        properties.setSecretKey("test_sk_payout");
        properties.setSecurityKey(KEY);
        when(events.claim(any(), any(), any())).thenReturn(1);
        when(transfers.findByIdempotencyKey(REF)).thenReturn(Optional.of(transfer));
        when(transfers.findPayoutId("PTR-1")).thenReturn(Optional.of("PO-1"));
        when(transfers.findById("PTR-1")).thenReturn(Optional.of(transfer));
        when(transfers.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(payouts.findMarketplaceOrderId("PO-1")).thenReturn(Optional.empty());
        when(payouts.findByPayoutIdForUpdate("PO-1")).thenReturn(Optional.of(payout));
        when(payouts.findById("PO-1")).thenReturn(Optional.of(payout));
        when(sellers.findByProviderSellerId("ts_1")).thenReturn(Optional.of(seller));
        when(accounts.findBySellerIdForUpdate("SELLER-1")).thenReturn(Optional.of(account));
    }

    @Test
    void forgedCompletedPayoutBodyDoesNotReleaseWhileTheProviderIsStillSending() {
        transfer.setProviderTransferId("tp_1");
        toss.expect(requestTo(BASE + "/v2/payouts/tp_1")).andRespond(payoutAnswer("tp_1", REF, "IN_PROGRESS"));

        process("payout.changed", payoutBody("tp_1", "COMPLETED"));

        assertEquals(PayoutTransferStatus.PROCESSING, transfer.getStatus());
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, payout.getStatus());
        verify(notifications, never()).notifySeller(any(), any(), any(), any(), any(), any(), any());
        finishedAs("SUCCEEDED");
        toss.verify();
    }

    @Test
    void lostResponseIsRecoveredThroughTheEventIdAfterTheProviderConfirmsTheReference() {
        toss.expect(requestTo(BASE + "/v2/payouts/tp_1")).andRespond(payoutAnswer("tp_1", REF, "COMPLETED"));

        process("payout.changed", payoutBody("tp_1", "IN_PROGRESS"));

        assertEquals(PayoutTransferStatus.SUCCEEDED, transfer.getStatus());
        assertEquals("tp_1", transfer.getProviderTransferId());
        assertEquals(SellerPayoutStatus.RELEASED, payout.getStatus());
        finishedAs("SUCCEEDED");
    }

    @Test
    void forgedTransferIdThatBelongsToAnotherPayoutIsNeverStored() {
        toss.expect(requestTo(BASE + "/v2/payouts/tp_other"))
                .andRespond(payoutAnswer("tp_other", "seller-payout:PO-OTHER", "COMPLETED"));

        process("payout.changed", payoutBody("tp_other", "COMPLETED"));

        assertUntouchedTransfer();
    }

    @Test
    void transferIdThatIsNotAnIdentifierIsNotSentToTheProvider() {
        toss.expect(requestTo(Matchers.startsWith(BASE + "/v2/payouts?payoutDateGte=")))
                .andRespond(withSuccess(encrypt(Map.of("items", java.util.List.of())), MediaType.TEXT_PLAIN));

        process("payout.changed", payoutBody("../sellers/ts_1", "COMPLETED"));

        toss.verify();
        assertUntouchedTransfer();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 429, 500})
    void failedPayoutLookupKeepsTheEventRetryable(int status) {
        toss.expect(requestTo(BASE + "/v2/payouts/tp_1")).andRespond(withStatus(HttpStatus.valueOf(status)));

        process("payout.changed", payoutBody("tp_1", "COMPLETED"));

        assertUntouchedTransfer();
    }

    @Test
    void sandboxPayoutEventIsConfirmedByTheSandboxGateway() {
        TossPayoutsSandboxGateway sandbox = new TossPayoutsSandboxGateway(jweCodec, properties);
        transfer.setProvider(TossPayoutsSandboxGateway.PROVIDER_NAME);
        String providerId = sandbox.transfer(new SellerPayoutTransferGateway.TransferRequest(
                "PO-1", "SELLER-1", "tok_1", "ts_1", "SCHEDULED", LocalDate.of(2026, 11, 20),
                PayoutSubmissionPolicy.TRANSACTION_DESCRIPTION, transfer.getAmount(), "KRW", REF)).providerTransferId();
        transfer.setProviderTransferId(providerId);
        sandbox.forceSandboxPayoutOutcome(providerId, REF, "COMPLETED", null, null);

        service(sandbox, sandbox).processEvent(event("payout.changed", payoutBody(providerId, "COMPLETED")));

        assertEquals(PayoutTransferStatus.SUCCEEDED, transfer.getStatus());
        assertEquals(SellerPayoutStatus.RELEASED, payout.getStatus());
        finishedAs("SUCCEEDED");
    }

    @Test
    void sellerStatusComesFromTheProviderInsteadOfTheBody() {
        toss.expect(requestTo(BASE + "/v2/sellers/ts_1")).andRespond(withSuccess(
                encrypt(Map.of("id", "ts_1", "refSellerId", "ESSELLER1", "status", "KYC_REQUIRED")), MediaType.TEXT_PLAIN));

        process("seller.changed", "{\"data\":{\"id\":\"ts_1\",\"status\":\"APPROVED\"}}");

        assertEquals(ProviderSellerStatus.KYC_REQUIRED, seller.getProviderSellerStatus());
        assertEquals(ProviderSellerStatus.KYC_REQUIRED, account.getProviderSellerStatus());
        finishedAs("SUCCEEDED");
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 429, 500})
    void failedSellerLookupKeepsTheStatusAndTheEventRetryable(int status) {
        toss.expect(requestTo(BASE + "/v2/sellers/ts_1")).andRespond(withStatus(HttpStatus.valueOf(status)));

        process("seller.changed", "{\"data\":{\"id\":\"ts_1\",\"status\":\"REJECTED\"}}");

        assertEquals(ProviderSellerStatus.APPROVED, seller.getProviderSellerStatus());
        verify(sellers, never()).save(any());
        verify(accounts, never()).save(any());
        finishedAs("FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"id\":\"ts_1\"}", "{\"id\":\"ts_1\",\"status\":\"NEW_STATUS\"}",
            "{\"id\":\"ts_2\",\"status\":\"KYC_REQUIRED\"}"})
    void sellerAnswerWithoutAKnownStatusKeepsTheEventRetryable(String answer) {
        toss.expect(requestTo(BASE + "/v2/sellers/ts_1"))
                .andRespond(withSuccess(encrypt(objectMapper.readValue(answer, Map.class)), MediaType.TEXT_PLAIN));

        process("seller.changed", "{\"data\":{\"id\":\"ts_1\",\"status\":\"APPROVED\"}}");

        assertEquals(ProviderSellerStatus.APPROVED, seller.getProviderSellerStatus());
        assertEquals(ProviderSellerStatus.APPROVED, account.getProviderSellerStatus());
        verify(notifications, never()).notifySeller(any(), any(), any(), any(), any(), any(), any());
        finishedAs("FAILED");
    }

    @Test
    void sellerWhoseAccountWasResubmittedDuringTheLookupIsNotOverwritten() {
        when(sellers.findByProviderSellerId("ts_1")).thenReturn(Optional.of(seller), Optional.empty());
        toss.expect(requestTo(BASE + "/v2/sellers/ts_1")).andRespond(withSuccess(
                encrypt(Map.of("id", "ts_1", "status", "APPROVED")), MediaType.TEXT_PLAIN));

        process("seller.changed", "{\"data\":{\"id\":\"ts_1\",\"status\":\"APPROVED\"}}");

        verify(sellers, never()).save(any());
        verify(accounts, never()).save(any());
        finishedAs("FAILED");
    }

    private void assertUntouchedTransfer() {
        assertEquals(PayoutTransferStatus.PROCESSING, transfer.getStatus());
        assertNull(transfer.getProviderTransferId());
        assertEquals(SellerPayoutStatus.READY_FOR_RELEASE, payout.getStatus());
        verify(transfers, never()).saveAndFlush(any());
        finishedAs("FAILED");
    }

    private void finishedAs(String status) {
        verify(events).finish(eq("EV-1"), any(), eq(status), any(), any());
    }

    private void process(String eventType, String body) {
        service(new TossPayoutsSellerPayoutTransferGateway(restTemplate, objectMapper, properties),
                new TossPayoutsSellerOnboardingGateway(restTemplate, properties, objectMapper))
                .processEvent(event(eventType, body));
    }

    private TossWebhookEvent event(String eventType, String body) {
        return TossWebhookEvent.builder().eventId("EV-1").eventType(eventType).rawPayload(body).build();
    }

    private String payoutBody(String id, String status) {
        return "{\"data\":{\"id\":\"" + id + "\",\"refPayoutId\":\"" + REF + "\",\"status\":\"" + status
                + "\",\"amount\":{\"currency\":\"KRW\",\"value\":13591}}}";
    }

    private org.springframework.test.web.client.ResponseCreator payoutAnswer(String id, String ref, String status) {
        return withSuccess(encrypt(Map.of("id", id, "refPayoutId", ref, "status", status,
                "amount", Map.of("currency", "KRW", "value", 13591))), MediaType.TEXT_PLAIN);
    }

    private String encrypt(Map<String, Object> entityBody) {
        return jweCodec.encrypt(Map.of("version", "2026-01-01", "entityBody", entityBody), KEY);
    }

    @SuppressWarnings("unchecked")
    private TossWebhookService service(SellerPayoutTransferGateway payoutGateway, SellerOnboardingGateway sellerGateway) {
        ObjectProvider<SellerPayoutTransferGateway> payoutGateways = mock(ObjectProvider.class);
        when(payoutGateways.getIfAvailable()).thenReturn(payoutGateway);
        ObjectProvider<SellerOnboardingGateway> sellerGateways = mock(ObjectProvider.class);
        when(sellerGateways.getIfAvailable()).thenReturn(sellerGateway);
        TossWebhookService service = new TossWebhookService(events, mock(PaymentRecordRepository.class),
                mock(TossPaymentIntentService.class), mock(MarketplaceOrderService.class), mock(TossPaymentsGateway.class),
                new TossPaymentsProperties(), objectMapper, new SimpleMeterRegistry(),
                mock(RefundLedgerWriter.class), mock(RefundRecoveryService.class));
        service.setSettlementWebhookDependencies(jweCodec, properties, transfers, payouts,
                new PayoutTransferClaimWriter(payouts, transfers, mock(MarketplaceOrderRepository.class),
                        mock(CommerceSettlementGuard.class), accounts,
                        new PayoutSubmissionPolicy(new PayoutBusinessCalendar(""), properties)),
                sellers, accounts, notifications, payoutGateways, sellerGateways,
                mock(PlatformTransactionManager.class));
        return service;
    }
}
