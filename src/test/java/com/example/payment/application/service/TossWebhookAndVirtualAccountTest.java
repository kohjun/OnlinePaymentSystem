package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.entity.TossWebhookEvent;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TossWebhookAndVirtualAccountTest {

    private static final String TEST_HEX_KEY =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void gatewayParsesVirtualAccountWaitingForDepositDetails() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TossPaymentsProperties props = new TossPaymentsProperties();
        props.setSecretKey("test_sk_payments");
        props.setBaseUrl("https://api.tosspayments.com");
        TossPaymentsGateway gateway = new TossPaymentsGateway(restTemplate, objectMapper, props);

        server.expect(requestTo("https://api.tosspayments.com/v1/payments/pk_va_1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {
                          "paymentKey": "pk_va_1",
                          "orderId": "ORD-VA-1",
                          "status": "WAITING_FOR_DEPOSIT",
                          "totalAmount": 50000,
                          "currency": "KRW",
                          "virtualAccount": {
                            "bankCode": "088",
                            "accountNumber": "419283710293",
                            "customerName": "홍길동",
                            "dueDate": "2026-11-18T14:00:00+09:00"
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        PaymentGatewayResult result = gateway.getPaymentStatus("pk_va_1");
        assertFalse(result.isSuccess());
        assertEquals("WAITING_FOR_DEPOSIT", result.getGatewayStatus());
        assertEquals(PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT, result.observation());
        assertEquals("신한은행", result.getVirtualAccountBank());
        assertEquals("419283710293", result.getVirtualAccountNumber());
        assertEquals("홍길동", result.getDepositorName());
        assertNotNull(result.getVirtualAccountDueDate());
    }

    @Test
    void webhookHandlesDepositCallbackAndEncryptedPayoutAndSellerChangedEvents() {
        TossWebhookEventRepository whRepo = mock(TossWebhookEventRepository.class);
        PaymentRecordRepository payRepo = mock(PaymentRecordRepository.class);
        TossPaymentIntentService intentService = mock(TossPaymentIntentService.class);
        MarketplaceOrderService orderService = mock(MarketplaceOrderService.class);
        TossPaymentsGateway paymentsGateway = mock(TossPaymentsGateway.class);
        TossPaymentsProperties paymentsProps = new TossPaymentsProperties();
        paymentsProps.getWebhook().setEnabled(true);
        paymentsProps.getWebhook().setPathToken("secret-token");

        TossPayoutJweCodec jweCodec = new TossPayoutJweCodec(objectMapper);
        TossPayoutsProperties payoutsProps = new TossPayoutsProperties();
        payoutsProps.setSecretKey("test_sk_payout");
        payoutsProps.setSecurityKey(TEST_HEX_KEY);

        SellerPayoutTransferRepository transferRepo = mock(SellerPayoutTransferRepository.class);
        SellerPayoutRepository payoutRepo = mock(SellerPayoutRepository.class);
        PayoutTransferClaimWriter claimWriter = mock(PayoutTransferClaimWriter.class);
        SellerProfileRepository sellerRepo = mock(SellerProfileRepository.class);
        SellerPayoutAccountRepository accountRepo = mock(SellerPayoutAccountRepository.class);
        MarketplaceNotificationService notifService = mock(MarketplaceNotificationService.class);
        SellerPayoutTransferGateway payoutGateway = mock(SellerPayoutTransferGateway.class);
        SellerOnboardingGateway onboardingGateway = mock(SellerOnboardingGateway.class);
        when(payoutGateway.providerName()).thenReturn("TOSS_PAYOUTS");
        @SuppressWarnings("unchecked")
        ObjectProvider<SellerPayoutTransferGateway> payoutGateways = mock(ObjectProvider.class);
        when(payoutGateways.getIfAvailable()).thenReturn(payoutGateway);
        @SuppressWarnings("unchecked")
        ObjectProvider<SellerOnboardingGateway> onboardingGateways = mock(ObjectProvider.class);
        when(onboardingGateways.getIfAvailable()).thenReturn(onboardingGateway);

        TossWebhookService webhookService = new TossWebhookService(
                whRepo, payRepo, intentService, orderService, paymentsGateway,
                paymentsProps, objectMapper, new SimpleMeterRegistry(),
                mock(RefundLedgerWriter.class), mock(RefundRecoveryService.class)
        );
        webhookService.setSettlementWebhookDependencies(
                jweCodec, payoutsProps, transferRepo, payoutRepo,
                claimWriter, sellerRepo, accountRepo, notifService, payoutGateways, onboardingGateways,
                mock(org.springframework.transaction.PlatformTransactionManager.class)
        );

        when(whRepo.findByDedupeKey(any())).thenReturn(Optional.empty());
        when(whRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(whRepo.claim(any(), any(), any())).thenReturn(1);

        // 1) DEPOSIT_CALLBACK with DONE virtual account confirmation
        var depositReceipt = webhookService.receive("secret-token", """
                {"secret":"s_va","orderId":"ORD-VA-1","status":"DONE","transactionKey":"tx_va_1"}
                """);
        assertEquals("PENDING", depositReceipt.processingStatus());
        TossWebhookEvent depositEvent = TossWebhookEvent.builder()
                .eventId(depositReceipt.eventId())
                .eventType("DEPOSIT_CALLBACK")
                .orderId("ORD-VA-1")
                .paymentStatus("DONE")
                .rawPayload("{}")
                .build();
        when(paymentsGateway.getPaymentStatusByPaymentId("ORD-VA-1")).thenReturn(
                PaymentGatewayResult.builder()
                        .success(true).gatewayStatus("APPROVED")
                        .transactionId("pk_va_1").orderId("ORD-VA-1")
                        .build()
        );
        webhookService.processEvent(depositEvent);
        verify(intentService).recoverIntentByProviderReference("pk_va_1", "ORD-VA-1");

        // 2) Encrypted payout.changed COMPLETED webhook
        String encryptedPayout = jweCodec.encrypt(Map.of(
                "eventType", "payout.changed",
                "data", Map.of(
                        "id", "tp_live_55",
                        "refPayoutId", "seller-payout:PO-55",
                        "status", "COMPLETED",
                        "amount", Map.of("currency", "KRW", "value", 85480)
                )
        ), TEST_HEX_KEY);
        SellerPayoutTransfer existingTransfer = SellerPayoutTransfer.builder()
                .transferId("PTR-55").payoutId("PO-55").idempotencyKey("seller-payout:PO-55")
                .provider("TOSS_PAYOUTS").providerTransferId("tp_live_55")
                .payoutDate(LocalDate.of(2026, 11, 20))
                .amount(new BigDecimal("85480")).currency("KRW")
                .status(PayoutTransferStatus.PROCESSING).build();
        SellerPayoutTransferGateway.TransferResult providerReceipt = new SellerPayoutTransferGateway.TransferResult(
                PayoutTransferStatus.SUCCEEDED, "tp_live_55", null, "seller-payout:PO-55",
                new BigDecimal("85480"), "KRW");
        when(payoutGateway.getStatus("tp_live_55", "seller-payout:PO-55", LocalDate.of(2026, 11, 20))).thenReturn(providerReceipt);
        when(transferRepo.findByIdempotencyKey("seller-payout:PO-55")).thenReturn(Optional.of(existingTransfer));
        when(claimWriter.observe(eq("PTR-55"), any())).thenReturn(SellerPayoutTransfer.builder()
                .transferId("PTR-55").payoutId("PO-55").amount(new BigDecimal("85480"))
                .currency("KRW").status(PayoutTransferStatus.SUCCEEDED).build());
        when(payoutRepo.findById("PO-55")).thenReturn(Optional.of(SellerPayout.builder()
                .payoutId("PO-55").sellerId("SELLER-55").build()));

        webhookService.receive("secret-token", encryptedPayout);
        TossWebhookEvent payoutEvent = TossWebhookEvent.builder()
                .eventId("EV-PO-55").eventType("payout.changed")
                .rawPayload(jweCodec.decryptToJson(encryptedPayout, TEST_HEX_KEY))
                .build();
        webhookService.processEvent(payoutEvent);
        verify(claimWriter).observe("PTR-55", providerReceipt);
        verify(notifService).notifySeller(eq("SELLER-55"), eq("PAYOUT_RELEASED"), any(), any(), any(), any(), any());

        // 3) seller.changed APPROVED webhook
        SellerProfile seller = SellerProfile.builder()
                .sellerId("SELLER-55").providerSellerId("ts_55")
                .providerSellerStatus(ProviderSellerStatus.APPROVAL_REQUIRED).build();
        when(sellerRepo.findByProviderSellerId("ts_55")).thenReturn(Optional.of(seller));
        when(accountRepo.findBySellerIdForUpdate("SELLER-55")).thenReturn(Optional.of(SellerPayoutAccount.builder()
                .payoutAccountId("PA-55").sellerId("SELLER-55").build()));
        when(onboardingGateway.getSellerStatus("ts_55")).thenReturn(new SellerOnboardingGateway.SellerOnboardingResult(
                true, "TOSS_PAYOUTS", "ts_55", "ESSELLER55", ProviderSellerStatus.APPROVED, null, null));

        webhookService.processEvent(TossWebhookEvent.builder()
                .eventId("EV-SL-55").eventType("seller.changed")
                .rawPayload("{\"eventType\":\"seller.changed\",\"data\":{\"id\":\"ts_55\",\"status\":\"APPROVED\"}}")
                .build());
        assertEquals(ProviderSellerStatus.APPROVED, seller.getProviderSellerStatus());
        verify(sellerRepo).save(seller);
    }
}
