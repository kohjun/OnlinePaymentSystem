package com.example.payment.application.service;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** 발급된 가상계좌로 입금을 계속 기다릴지, 언제 포기할지 정한다. */
@Component
@RequiredArgsConstructor
public class VirtualAccountPolicy {

    /** 구매자가 다른 결제수단으로 결제하기로 해 놓고 토스 창에서 가상계좌를 골랐다. */
    public static final String METHOD_MISMATCH = "METHOD_MISMATCH";
    /** 토스 응답에 입금 기한이 없어 언제 재고를 풀어도 되는지 알 수 없다. */
    public static final String DUE_DATE_UNKNOWN = "DUE_DATE_UNKNOWN";
    /** 브라우저에서 입금 기한을 서버 설정보다 길게 바꿨다. */
    public static final String DUE_DATE_TOO_LONG = "DUE_DATE_TOO_LONG";
    public static final String BUYER_CANCELLED = "BUYER_CANCELLED";
    public static final String EXPIRED = "EXPIRED";
    /** 입금 완료가 취소된 뒤 다시 입금되지 않았다. */
    public static final String REVERSED = "REVERSED";
    /** 주문을 끝낸 뒤 입금이 확인돼 돌려줘야 한다. */
    public static final String LATE_DEPOSIT = "LATE_DEPOSIT";

    /** 결제창에서 기한을 고른 뒤 승인 요청이 도착할 때까지 걸리는 시간. */
    private static final int DUE_DATE_SLACK_MINUTES = 60;

    private final TossPaymentsProperties properties;

    /**
     * 이 시각이 지나도록 입금되지 않았으면 입금되지 않은 것으로 본다.
     *
     * @return 입금 기한을 모르면 null. 기한을 모르는 계좌는 시간이 지났다는 이유로 닫지 않는다.
     */
    public LocalDateTime deadline(PaymentRecord payment) {
        LocalDateTime due = payment.getVirtualAccountDueDate();
        if (due == null) {
            return null;
        }
        LocalDateTime reversedAt = payment.getDepositReversedAt();
        LocalDateTime base = reversedAt != null && reversedAt.isAfter(due) ? reversedAt : due;
        return base.plusMinutes(properties.getVirtualAccountExpiryGraceMinutes());
    }

    public boolean isOverdue(PaymentRecord payment, LocalDateTime now) {
        LocalDateTime deadline = deadline(payment);
        return deadline != null && now.isAfter(deadline);
    }

    /**
     * 막 발급된 계좌를 받아들일 수 없는 이유.
     *
     * 서버가 아는 결제수단은 브라우저가 보낸 값뿐이라, 구매자가 실제로 고른 수단은 토스 응답으로만 확인할 수 있다.
     *
     * @return 받아들일 수 있으면 null
     */
    public String rejectionOf(String requestedMethod, LocalDateTime requestedAt, PaymentGatewayResult issued) {
        if (!isVirtualAccount(requestedMethod)) {
            return METHOD_MISMATCH;
        }
        LocalDateTime due = issued.getVirtualAccountDueDate();
        if (due == null) {
            return DUE_DATE_UNKNOWN;
        }
        LocalDateTime longestDue = requestedAt.plusHours(properties.getVirtualAccountValidHours())
                .plusMinutes(DUE_DATE_SLACK_MINUTES);
        return due.isAfter(longestDue) ? DUE_DATE_TOO_LONG : null;
    }

    public static boolean isVirtualAccount(String paymentMethod) {
        return paymentMethod != null && "VIRTUAL_ACCOUNT".equalsIgnoreCase(paymentMethod.trim());
    }

    /** 입금을 받지 않고 끝난 주문의 구매자에게 보여 줄 문장. */
    public static String closedMessage(String reason) {
        return switch (reason == null ? "" : reason) {
            case METHOD_MISMATCH -> "선택한 결제수단과 다른 가상계좌가 발급되어 취소했습니다. 다시 결제해 주세요.";
            case DUE_DATE_UNKNOWN, DUE_DATE_TOO_LONG -> "입금 기한을 확인할 수 없는 가상계좌라 취소했습니다. 다시 결제해 주세요.";
            case BUYER_CANCELLED -> "입금 전에 가상계좌 결제를 취소했습니다.";
            case EXPIRED -> "입금 기한이 지나 주문이 취소되었습니다.";
            case REVERSED -> "입금이 취소된 뒤 다시 입금되지 않아 주문이 취소되었습니다.";
            default -> "가상계좌가 취소되어 주문을 완료하지 못했습니다.";
        };
    }
}
