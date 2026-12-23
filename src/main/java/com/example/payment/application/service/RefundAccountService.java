package com.example.payment.application.service;

import com.example.payment.domain.repository.RefundRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.application.dto.PaymentRefundResult;
import com.example.payment.application.dto.RefundReceiveAccount;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.BankCodeRegistry;
import com.example.payment.infrastructure.security.PayoutAccountNumberCipher;
import com.example.payment.presentation.dto.request.RefundAccountRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 가상계좌로 입금한 돈을 돌려줄 구매자 계좌.
 *
 * 토스는 입금된 가상계좌를 취소할 때 환불 계좌를 요구한다. 계좌번호는 암호화해 결제 의도에만 저장하고,
 * 워크플로 요청, 로그, 응답에는 넣지 않는다.
 */
@Service
@RequiredArgsConstructor
public class RefundAccountService {

    private static final int MAX_HOLDER_LENGTH = 60;

    private final TossPaymentIntentRepository intents;
    private final PayoutAccountNumberCipher cipher;
    private final PaymentRecordRepository payments;
    private final RefundRecordRepository refunds;

    public void validate(RefundAccountRequest account) {
        if (account == null) {
            throw invalid("REFUND_ACCOUNT_REQUIRED", "가상계좌로 결제하려면 환불받을 계좌를 입력해 주세요.");
        }
        if (BankCodeRegistry.toPaymentsCode(account.getBankCode()) == null) {
            throw invalid("INVALID_REFUND_ACCOUNT", "환불받을 은행을 선택해 주세요.");
        }
        if (!digits(account.getAccountNumber()).matches("\\d{6,20}")) {
            throw invalid("INVALID_REFUND_ACCOUNT", "환불받을 계좌번호를 숫자 6~20자리로 입력해 주세요.");
        }
        String holder = trimmed(account.getHolderName());
        if (holder.isEmpty() || holder.length() > MAX_HOLDER_LENGTH) {
            throw invalid("INVALID_REFUND_ACCOUNT", "환불받을 계좌의 예금주명을 60자 이내로 입력해 주세요.");
        }
    }

    /** 검증한 계좌를 의도에 적는다. 저장은 호출자가 한다. */
    public void apply(TossPaymentIntent intent, RefundAccountRequest account) {
        String number = digits(account.getAccountNumber());
        intent.setRefundBankCode(account.getBankCode().trim());
        intent.setRefundAccountEncrypted(cipher.encrypt(number));
        intent.setRefundAccountLast4(number.substring(number.length() - 4));
        intent.setRefundHolderName(trimmed(account.getHolderName()));
        intent.setRefundAccountVersion(intent.getRefundAccountVersion() + 1);
    }

    /** 같은 결제 요청을 다시 보내면서 환불 계좌만 바꿨는지. */
    public boolean conflicts(TossPaymentIntent existing, RefundAccountRequest account) {
        return account != null && VirtualAccountPolicy.isVirtualAccount(existing.getPaymentMethod())
                && !sameAccount(existing, account);
    }

    /**
     * 구매자가 환불 계좌를 등록하거나 고친다. 버전이 올라가야 거절된 환불을 다시 보낼 수 있다.
     *
     * @return 이 계좌를 기다리며 멈춘 환불이 있으면 그 결제 ID
     */
    @Transactional
    public Optional<String> replace(String orderId, RefundAccountRequest account) {
        validate(account);
        String intentId = intents.findByOrderId(orderId).map(TossPaymentIntent::getIntentId)
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Payment intent not found."));
        TossPaymentIntent intent = intents.findByIdForUpdate(intentId).orElseThrow();
        if (!sameAccount(intent, account)) {
            apply(intent, account);
            intents.save(intent);
        }
        return payments.findByOrderId(orderId).map(PaymentRecord::getPaymentId).filter(this::needsCorrection);
    }

    /** 환불 계좌 때문에 멈춘 환불이 있는지. */
    @Transactional(readOnly = true)
    public boolean needsCorrection(String paymentId) {
        return refunds.findByPaymentIdAndStatusInOrderByCreatedAtAsc(paymentId, Set.of("FAILED")).stream()
                .anyMatch(refund -> PaymentRefundResult.isAccountProblem(refund.getFailureReason()));
    }

    /** 복호화할 수 없는 계좌는 등록되지 않은 것과 같이 다룬다. 구매자가 다시 입력하면 환불이 이어진다. */
    public Optional<RefundReceiveAccount> find(PaymentRecord payment) {
        TossPaymentIntent intent = intents.findByOrderId(payment.getOrderId()).orElse(null);
        String number = intent == null ? null : cipher.decrypt(intent.getRefundAccountEncrypted());
        if (number == null) {
            return Optional.empty();
        }
        return Optional.of(new RefundReceiveAccount(
                BankCodeRegistry.toPaymentsCode(intent.getRefundBankCode()), number, intent.getRefundHolderName()));
    }

    private boolean sameAccount(TossPaymentIntent intent, RefundAccountRequest account) {
        return intent.getRefundAccountEncrypted() != null
                && Objects.equals(intent.getRefundBankCode(), trimmed(account.getBankCode()))
                && Objects.equals(intent.getRefundHolderName(), trimmed(account.getHolderName()))
                && Objects.equals(cipher.decrypt(intent.getRefundAccountEncrypted()), digits(account.getAccountNumber()));
    }

    /** 구매자는 하이픈이나 공백을 섞어 입력하지만 토스는 숫자만 받는다. */
    private String digits(String value) {
        return value == null ? "" : value.replaceAll("[\\s-]", "");
    }

    private String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    private MarketplaceCheckoutException invalid(String code, String message) {
        return new MarketplaceCheckoutException(HttpStatus.BAD_REQUEST, code, message);
    }
}
