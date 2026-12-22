package com.example.payment.application.service;

import com.example.payment.domain.model.marketplace.PayoutTransferStatus;

import java.math.BigDecimal;
import java.time.LocalDate;

public interface SellerPayoutTransferGateway {

    String providerName();

    /**
     * 제공자가 공개·계약한 API 스펙(경로, 본문 암호화, 수취인 등록, 상태 조회)과
     * sandbox 증빙으로 맞춰 본 어댑터인지. 기본값은 false라서, 새 어댑터는
     * 검증을 마치고 명시적으로 선언해야 상용 readiness를 통과한다.
     */
    default boolean providerContractVerified() {
        return false;
    }

    /**
     * 제공자에 등록하고 심사를 통과한 셀러에게만 보낼 수 있는지. true면 송금을 시작하기 전에
     * 셀러 상태·한도·지급일·원 단위 금액을 확인한다.
     */
    default boolean requiresRegisteredSeller() {
        return false;
    }

    TransferResult transfer(TransferRequest request);

    /**
     * @param payoutDate 제공자 송금 ID를 모를 때 기간 조회의 중심으로 쓸 지급일
     */
    TransferResult getStatus(String providerTransferId, String idempotencyKey, LocalDate payoutDate);

    record TransferRequest(
            String payoutId,
            String sellerId,
            String accountRef,
            String providerSellerId,
            String scheduleType,
            LocalDate payoutDate,
            String transactionDescription,
            BigDecimal amount,
            String currency,
            String idempotencyKey
    ) {
    }

    /** 영수증이 없는 결과가 무엇을 증명하는지. 대부분은 아무것도 증명하지 않는다. */
    enum Proof {
        NONE,
        /** 제공자가 검증 오류로 거절했거나 요청을 보내기 전에 멈춰 송금이 만들어지지 않았다. */
        NOT_CREATED,
        /** 지급일 주변을 끝까지 조회했지만 없었다. 이것만으로는 실패로 보지 않는다. */
        ABSENT
    }

    // Provider observations are not final ledger decisions; the writer verifies receipt evidence.
    record TransferResult(
            PayoutTransferStatus status,
            String providerTransferId,
            String failureReason,
            String referenceKey,
            BigDecimal amount,
            String currency,
            Proof proof
    ) {
        public TransferResult(PayoutTransferStatus status, String providerTransferId, String failureReason,
                              String referenceKey, BigDecimal amount, String currency) {
            this(status, providerTransferId, failureReason, referenceKey, amount, currency, Proof.NONE);
        }

        public TransferResult(PayoutTransferStatus status, String providerTransferId, String failureReason) {
            this(status, providerTransferId, failureReason, null, null, null);
        }

        public static TransferResult unknown(String reason) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, null, reason);
        }

        public static TransferResult succeeded(String providerTransferId) {
            return new TransferResult(PayoutTransferStatus.SUCCEEDED, providerTransferId, null);
        }

        public static TransferResult notCreated(String referenceKey, String reason) {
            return new TransferResult(PayoutTransferStatus.FAILED, null, reason, referenceKey, null, null, Proof.NOT_CREATED);
        }

        public static TransferResult absent(String reason) {
            return new TransferResult(PayoutTransferStatus.UNKNOWN, null, reason, null, null, null, Proof.ABSENT);
        }
    }
}
