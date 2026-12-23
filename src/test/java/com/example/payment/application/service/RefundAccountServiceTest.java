package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentRefundResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.RefundRecord;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.RefundRecordRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import com.example.payment.infrastructure.security.PayoutAccountNumberCipher;
import com.example.payment.presentation.dto.request.RefundAccountRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RefundAccountServiceTest {

    private final TossPaymentIntentRepository intents = mock(TossPaymentIntentRepository.class);
    private final PaymentRecordRepository payments = mock(PaymentRecordRepository.class);
    private final RefundRecordRepository refunds = mock(RefundRecordRepository.class);
    private final RefundAccountService service = new RefundAccountService(
            intents, new PayoutAccountNumberCipher("", new TossPayoutsProperties()), payments, refunds);
    private final TossPaymentIntent intent = TossPaymentIntent.builder().intentId("I-1").orderId("ORD-1")
            .paymentMethod("VIRTUAL_ACCOUNT").build();
    private final PaymentRecord payment = PaymentRecord.builder().paymentId("PAY-1").orderId("ORD-1").build();

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "none, 1002003004005,         구매자",
            "999,  1002003004005,         구매자",
            "088,  12345,                 구매자",
            "088,  123456789012345678901, 구매자",
            "088,  계좌번호,              구매자",
            "088,  1002003004005,         none"
    })
    void rejectsAccountsTossWouldNotAccept(String bank, String number, String holder) {
        assertThrows(MarketplaceCheckoutException.class, () -> service.validate(account(bank, number, holder)));
        assertThrows(MarketplaceCheckoutException.class, () -> service.validate(null));
    }

    @Test
    void storesTheNumberEncryptedAndConvertsTheBankCodeForTheRefundRequest() {
        service.apply(intent, account("004", "100-2003-004005", " 구매자 "));
        when(intents.findByOrderId("ORD-1")).thenReturn(Optional.of(intent));

        assertFalse(intent.getRefundAccountEncrypted().contains("1002003004005"));
        assertEquals("4005", intent.getRefundAccountLast4());
        var stored = service.find(payment).orElseThrow();
        assertEquals("06", stored.bankCode());
        assertEquals("1002003004005", stored.accountNumber());
        assertEquals("구매자", stored.holderName());
    }

    @Test
    void onlyAChangedAccountCanRetryARefundThatFailedBecauseOfTheAccount() {
        service.apply(intent, account("088", "1002003004005", "구매자"));
        when(intents.findByOrderId("ORD-1")).thenReturn(Optional.of(intent));
        when(intents.findByIdForUpdate("I-1")).thenReturn(Optional.of(intent));
        when(payments.findByOrderId("ORD-1")).thenReturn(Optional.of(payment));
        when(refunds.findByPaymentIdAndStatusInOrderByCreatedAtAsc(eq("PAY-1"), any())).thenReturn(List.of(
                RefundRecord.builder().status("FAILED")
                        .failureReason(PaymentRefundResult.ACCOUNT_REJECTED + ": INVALID_REFUND_ACCOUNT_NUMBER").build()));

        assertEquals(Optional.of("PAY-1"), service.replace("ORD-1", account("088", "1002003004005", "구매자")));
        assertEquals(1, intent.getRefundAccountVersion(), "The same account must not look like a correction");

        service.replace("ORD-1", account("088", "9998887776665", "구매자"));
        assertEquals(2, intent.getRefundAccountVersion());
        assertTrue(service.needsCorrection("PAY-1"));
    }

    @Test
    void anAccountThatCannotBeDecryptedCountsAsMissingUntilTheBuyerEntersItAgain() {
        service.apply(intent, account("088", "1002003004005", "구매자"));
        when(intents.findByOrderId("ORD-1")).thenReturn(Optional.of(intent));
        when(intents.findByIdForUpdate("I-1")).thenReturn(Optional.of(intent));
        RefundAccountService afterKeyChange = new RefundAccountService(intents,
                new PayoutAccountNumberCipher("ab".repeat(32), new TossPayoutsProperties()), payments, refunds);

        assertTrue(afterKeyChange.find(payment).isEmpty());

        afterKeyChange.replace("ORD-1", account("088", "1002003004005", "구매자"));
        assertEquals(2, intent.getRefundAccountVersion(), "Entering the same number again must let the refund retry");
        assertEquals("1002003004005", afterKeyChange.find(payment).orElseThrow().accountNumber());
    }

    private RefundAccountRequest account(String bank, String number, String holder) {
        RefundAccountRequest account = new RefundAccountRequest();
        account.setBankCode(bank);
        account.setAccountNumber(number);
        account.setHolderName(holder);
        return account;
    }
}
