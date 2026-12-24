package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;

import java.time.ZoneId;
import java.time.ZonedDateTime;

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

    static NextAction contactMerchant(String message) {
        return new NextAction(Type.CONTACT_MERCHANT, Actor.CUSTOMER, message);
    }

    /** @param status 조회 시점의 상태. 기한이 지난 선점은 저장된 상태와 다르다. */
    static NextAction of(Booking booking, BookingStatus status) {
        return switch (status) {
            case HELD -> new NextAction(Type.CREATE_CHECKOUT, Actor.AGENT, "결제 링크를 만들어 고객에게 보여주세요.");
            case AWAITING_PAYMENT -> new NextAction(Type.PAY, Actor.CUSTOMER, "고객이 " + deadline(booking)
                    + "까지 결제 링크에서 직접 " + (booking.isFree()
                    ? "예약을 확정해야 합니다. 결제할 금액은 없습니다." : "결제해야 합니다."));
            case PAYMENT_PROCESSING -> new NextAction(Type.WAIT, Actor.SYSTEM,
                    "결제 결과를 확인하고 있습니다. 다시 결제하지 말고 기다려 주세요.");
            case CONFIRMED -> confirmed(booking);
            case PAYMENT_FAILED -> startOver(
                    "결제가 완료되지 않아 자리가 반환됐습니다. 결제된 금액은 없거나 모두 환불됐습니다. 예약하려면 다시 선점하세요.");
            case EXPIRED -> startOver("기한 안에 결제하지 않아 자리가 반환됐습니다. 예약하려면 다시 선점하세요.");
            case RELEASED -> new NextAction(Type.NONE, Actor.NOBODY, "선점을 해제했습니다. 결제된 금액은 없습니다.");
            case CANCELLED -> new NextAction(Type.NONE, Actor.NOBODY, booking.isFree()
                    ? "예약이 취소됐습니다." : "예약이 취소됐고 환불이 끝났습니다.");
        };
    }

    private static NextAction confirmed(Booking booking) {
        if (booking.getCancellation() == null) {
            return new NextAction(Type.NONE, Actor.NOBODY, "예약이 확정됐습니다.");
        }
        return switch (booking.getCancellation().getStatus()) {
            case AWAITING_APPROVAL -> new NextAction(Type.WAIT, Actor.MERCHANT, booking.isFree()
                    ? "사업자가 승인하면 취소됩니다. 아직 취소된 것이 아닙니다."
                    : "사업자가 취소를 승인하면 환불됩니다. 아직 환불된 것이 아닙니다.");
            case PROCESSING -> new NextAction(Type.WAIT, Actor.SYSTEM,
                    "사업자가 취소를 승인해 환불하고 있습니다. 아직 환불이 끝난 것이 아닙니다.");
            case REJECTED -> contactMerchant(
                    "사업자가 취소를 거절했습니다. 예약은 그대로 유효합니다. 궁금한 점은 예약한 곳에 문의해 주세요.");
            case FAILED -> contactMerchant(
                    "결제사가 환불을 거절해 취소하지 못했습니다. 예약은 그대로 유효합니다. 예약한 곳에 문의해 주세요.");
            case COMPLETED -> throw new IllegalStateException(
                    "Confirmed booking has a completed cancellation: " + booking.getBookingId());
        };
    }

    private static String deadline(Booking booking) {
        ZonedDateTime time = booking.getExpiresAt().atZone(ZoneId.of(booking.getTimeZone()));
        return time.getHour() + "시" + (time.getMinute() == 0 ? "" : " " + time.getMinute() + "분");
    }
}
