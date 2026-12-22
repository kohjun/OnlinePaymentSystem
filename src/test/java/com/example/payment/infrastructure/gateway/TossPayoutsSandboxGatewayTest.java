package com.example.payment.infrastructure.gateway;

import com.example.payment.application.service.SellerOnboardingGateway;
import com.example.payment.application.service.SellerPayoutTransferGateway;
import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.ProviderSellerStatus;
import com.example.payment.domain.model.marketplace.SellerBusinessType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TossPayoutsSandboxGatewayTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TossPayoutJweCodec jweCodec = new TossPayoutJweCodec(objectMapper);

    @Test
    void sandboxSimulatorIsNeverContractVerifiedForProdAndDrivesAsyncKycAndPayoutLifecycle() {
        TossPayoutsProperties props = new TossPayoutsProperties();
        props.setSandboxSimulatorEnabled(true);
        TossPayoutsSandboxGateway sandbox = new TossPayoutsSandboxGateway(jweCodec, props);

        assertEquals("TOSS_PAYOUTS_SANDBOX", sandbox.providerName());
        assertFalse(sandbox.providerContractVerified());
        assertTrue(sandbox.supports("TOSS_PAYOUTS_SANDBOX"));

        var registered = sandbox.registerSeller(new SellerOnboardingGateway.SellerOnboardingRequest(
                "SELLER-1",
                "ESSELLER01",
                SellerBusinessType.INDIVIDUAL,
                "홍길동",
                "홍상회",
                null,
                "hong@example.com",
                "01011112222",
                "004",
                "123456789012",
                "홍길동"
        ));
        assertTrue(registered.success());
        assertNotNull(registered.providerSellerId());
        assertEquals(ProviderSellerStatus.APPROVAL_REQUIRED, registered.status());

        var approved = sandbox.updateSandboxSellerStatus(registered.providerSellerId(), ProviderSellerStatus.APPROVED);
        assertEquals(ProviderSellerStatus.APPROVED, approved.status());

        var transfer = sandbox.transfer(new SellerPayoutTransferGateway.TransferRequest(
                "PO-100",
                "SELLER-1",
                "tok_004_1",
                registered.providerSellerId(),
                "SCHEDULED",
                LocalDate.now(),
                "EverySale 정산",
                new BigDecimal("85480.00"),
                "KRW",
                "seller-payout:PO-100"
        ));
        assertEquals(PayoutTransferStatus.PROCESSING, transfer.status());
        assertNotNull(transfer.providerTransferId());
        assertEquals("seller-payout:PO-100", transfer.referenceKey());

        var firstPoll = sandbox.getStatus(transfer.providerTransferId(), "seller-payout:PO-100");
        assertEquals(PayoutTransferStatus.PROCESSING, firstPoll.status());

        var secondPoll = sandbox.getStatus(transfer.providerTransferId(), "seller-payout:PO-100");
        assertEquals(PayoutTransferStatus.SUCCEEDED, secondPoll.status());

        String webhookJwe = sandbox.encryptWebhookEnvelope(Map.of(
                "eventType", "payout.changed",
                "data", Map.of("id", transfer.providerTransferId(), "status", "COMPLETED")
        ), "payout");
        JsonNode decrypted = jweCodec.decryptEnvelope(webhookJwe, sandbox.getEffectiveSecurityKey());
        assertEquals("payout.changed", decrypted.get("entityBody").get("eventType").asString(""));
    }
}
