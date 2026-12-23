package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookingStatus;

/**
 * 다음에 누가 무엇을 해야 하는지. 값은 docs/api/v1/openapi.yaml의 NextAction과 같다.
 *
 * @param message 사람에게 그대로 전달할 수 있는 안내
 */
public record NextAction(Type type, Actor actor, String message) {

    public enum Type { CREATE_CHECKOUT, PAY, WAIT, START_OVER, CONTACT_MERCHANT, NONE }

    public enum Actor { AGENT, CUSTOMER, MERCHANT, SYSTEM, NOBODY }

    static NextAction startOver(String message) {
        return new NextAction(Type.START_OVER, Actor.AGENT, message);
    }

    static NextAction of(BookingStatus status) {
        return switch (status) {
            case HELD -> new NextAction(Type.CREATE_CHECKOUT, Actor.AGENT, "결제 링크를 만들어 고객에게 보여주세요.");
            case EXPIRED -> startOver("기한 안에 결제하지 않아 자리가 반환됐습니다. 예약하려면 다시 선점하세요.");
            case RELEASED -> new NextAction(Type.NONE, Actor.NOBODY, "선점을 해제했습니다. 결제된 금액은 없습니다.");
            // 나머지 상태는 결제와 취소를 만드는 단계에서 생긴다.
            default -> throw new IllegalStateException("Booking status is not supported yet: " + status);
        };
    }
}
