package com.example.payment.application.service.booking;

import com.example.payment.application.service.InventoryHoldService;
import com.example.payment.application.service.TossIntentStateWriter;
import com.example.payment.application.service.merchant.MerchantService;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.model.booking.BookableSlot;
import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingIdempotencyKey;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.repository.BookableSlotRepository;
import com.example.payment.domain.repository.BookingIdempotencyKeyRepository;
import com.example.payment.domain.repository.BookingRepository;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.util.IdGenerator;
import com.example.payment.infrastructure.util.ResourceReservationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

/**
 * 예약을 만들고 상태를 바꾼다. 메서드 하나가 트랜잭션 하나이며 예약과 재고 선점을 함께 바꾼다. 결제의 시작과 결과는
 * {@link BookingPaymentWriter}가, 확정된 뒤의 취소는 {@link BookingCancellationWriter}가 적고, 그 밖의 클래스는 예약
 * 상태를 바꾸지 않는다.
 *
 * 잠그는 순서는 시간, API 키, 예약, 선점, 결제 의도, 재고다. {@link BookingCatalogService#putSlot}도 시간, 재고 순으로 잠근다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
class BookingWriter {

    private static final String HOLD_SOURCE = "BOOKING";
    private static final Duration IDEMPOTENCY_RETENTION = Duration.ofHours(24);
    private static final String ID_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int ID_LENGTH = 26;
    private static final String TOKEN_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final int TOKEN_LENGTH = 32;

    private final BookingRepository bookings;
    private final BookingIdempotencyKeyRepository idempotencyKeys;
    private final BookableSlotRepository slots;
    private final InventoryRepository inventories;
    private final InventoryHoldService holds;
    private final ResourceReservationService resources;
    private final TossPaymentIntentRepository paymentIntents;
    private final TossIntentStateWriter paymentIntentWriter;
    private final TossPaymentsProperties tossProperties;
    private final MerchantService merchants;
    private final SecureRandom random = new SecureRandom();

    /**
     * 멱등키, 예약, 재고 선점을 함께 저장한다. 실패하면 아무것도 남지 않으므로 같은 키로 다시 시도할 수 있다.
     *
     * @param idempotencyKey 없으면 null. 그때는 같은 내용으로 진행 중인 예약을 오류 대신 돌려준다
     * @throws InventoryHoldService.InsufficientInventoryException Redis나 DB의 잔여 수량이 모자랄 때.
     *                                                            다른 선점이 진행 중이면 매진이 아닐 수 있다.
     */
    @Transactional
    CreatedBooking create(BookingCaller caller, String idempotencyKey, BookingRequest request) {
        String tenantId = caller.tenantId();
        if (idempotencyKey != null) {
            if (!bookings.tryLock("booking-key:" + tenantId + "/" + idempotencyKey)) {
                throw new ApiProblemException(ApiErrorCode.IDEMPOTENCY_IN_PROGRESS,
                        "같은 Idempotency-Key의 요청을 처리하고 있습니다. 잠시 뒤 같은 요청을 다시 보내세요.");
            }
            BookingIdempotencyKey used = idempotencyKeys
                    .findById(new BookingIdempotencyKey.Key(tenantId, idempotencyKey))
                    .filter(key -> key.getExpiresAt().isAfter(Instant.now()))
                    .orElse(null);
            if (used != null) {
                return replay(caller, used, request);
            }
        }

        // 같은 고객의 요청은 차례로 처리한다. 겹치면 뒤의 요청이 중복 대신 매진으로 보일 수 있다.
        bookings.lock("booking-customer:" + tenantId + "/" + request.slotId() + "/" + request.customerReference());
        BookableSlot slot = slots.findForBooking(tenantId, request.slotId())
                .orElseThrow(() -> new ApiProblemException(ApiErrorCode.SLOT_NOT_FOUND,
                        "시간을 찾을 수 없습니다: " + request.slotId()));
        Instant now = now();
        // 이미 자리를 잡은 고객에게 매진이나 판매 마감이라고 답하지 않도록 중복부터 본다.
        Booking existing = bookings.findActive(tenantId, request.slotId(), request.customerReference()).orElse(null);
        if (existing != null) {
            if (idempotencyKey == null && caller.canSee(existing) && request.describes(existing)) {
                return new CreatedBooking(BookingView.of(existing, now), true);
            }
            throw duplicate(caller, existing);
        }
        SlotView offer = SlotView.of(slots.findRow(tenantId, request.slotId()).orElseThrow(), now);
        long totalPrice = checkOffer(offer, request);
        requireBelowUnpaidLimit(caller, now);

        Booking booking = Booking.builder()
                .bookingId(newBookingId()).tenantId(tenantId).apiKeyId(caller.apiKeyId())
                .slotId(offer.slotId()).customerReference(request.customerReference())
                .quantity(request.quantity()).status(BookingStatus.HELD)
                .offeringId(offer.offeringId()).offeringTitle(offer.title())
                .startsAt(offer.startsAt()).endsAt(offer.endsAt()).timeZone(offer.timeZone())
                .refundableUntil(offer.refundableUntil()).totalPrice(totalPrice)
                .expiresAt(now.plus(Duration.ofMinutes(request.holdMinutes())))
                .createdAt(now).updatedAt(now)
                .build();
        // 고객 식별자는 사업자가 정한 값이라 마켓 회원 번호와 같을 수 있다. 마켓에서 자기 예약으로 보이지 않게 예약 번호를 넣는다.
        holds.hold(booking.getBookingId(), slot.getProductId(), booking.getBookingId(), booking.getQuantity(),
                holdDeadline(booking), HOLD_SOURCE, HOLD_SOURCE, booking.getBookingId());
        booking = bookings.saveAndFlush(booking);
        if (idempotencyKey != null) {
            idempotencyKeys.save(BookingIdempotencyKey.builder()
                    .tenantId(tenantId).idempotencyKey(idempotencyKey).requestHash(request.fingerprint())
                    .bookingId(booking.getBookingId()).expiresAt(now.plus(IDEMPOTENCY_RETENTION))
                    .build());
        }
        return new CreatedBooking(BookingView.asCreated(booking), false);
    }

    /**
     * 먼저 시작한 선점이 끝나기를 기다렸다가 남은 수량을 읽는다. Redis 재고가 사라졌으면 DB의 수량으로 되살린다.
     */
    @Transactional
    int settledAvailability(String tenantId, String slotId) {
        String productId = slots.findById(new BookableSlot.Key(tenantId, slotId)).orElseThrow().getProductId();
        Inventory inventory = inventories.findByIdForUpdate(productId).orElseThrow();
        resources.changeCapacity("inventory:" + productId, inventory.getTotalQuantity(),
                inventory.getTotalQuantity() - inventory.getAvailableQuantity(), inventory.getReservedQuantity());
        return inventory.getAvailableQuantity();
    }

    /** 결제 링크를 만든다. 이미 있으면 같은 링크를 돌려준다. 돈은 움직이지 않는다. */
    @Transactional
    BookingView createCheckout(BookingCaller caller, String bookingId) {
        Booking booking = bookings.findForUpdate(bookingId).filter(caller::canSee)
                .orElseThrow(BookingWriter::notFound);
        Instant now = now();
        requireNotExpired(booking, now);
        switch (booking.getStatus()) {
            case HELD -> booking.awaitPayment(randomText(TOKEN_ALPHABET, TOKEN_LENGTH),
                    booking.isFree() ? null : openPayment(booking), now);
            case AWAITING_PAYMENT -> {
                // 만들어 둔 링크를 그대로 쓴다.
            }
            default -> throw invalidState(booking, "결제가 시작됐거나 끝난 예약은 결제 링크를 만들 수 없습니다.");
        }
        return BookingView.of(booking, now);
    }

    /**
     * 고객이 결제 페이지에서 입력한 이름과 연락처를 저장한다. 결제할 금액이 없는 예약은 바로 확정한다.
     *
     * @return 결제할 내용. 무료 예약이면 null
     */
    @Transactional
    TossPaymentIntent enterContact(String checkoutToken, String name, String phone) {
        Booking booking = bookings.findByCheckoutTokenForUpdate(checkoutToken)
                .orElseThrow(BookingWriter::linkNotFound);
        Instant now = now();
        requireNotExpired(booking, now);
        if (booking.getStatus() != BookingStatus.AWAITING_PAYMENT) {
            throw invalidState(booking, "이미 결제했거나 끝난 예약입니다.");
        }
        booking.enterContact(name, phone, now);
        if (!booking.isFree()) {
            return paymentIntents.findById(booking.getPaymentIntentId()).orElseThrow();
        }
        holds.confirm(booking.getBookingId(), null, null);
        booking.confirm(now);
        return null;
    }

    /** 이미 끝난 선점이면 현재 상태를 그대로 돌려준다. */
    @Transactional
    BookingView release(BookingCaller caller, String bookingId) {
        Booking booking = bookings.findForUpdate(bookingId).filter(caller::canSee)
                .orElseThrow(BookingWriter::notFound);
        Instant now = now();
        if (booking.isLapsedAt(now)) {
            expireLocked(booking);
            return BookingView.of(booking, now);
        }
        switch (booking.getStatus()) {
            case HELD, AWAITING_PAYMENT -> {
                freeHold(booking, "CANCELLED");
                booking.release(now);
            }
            case EXPIRED, RELEASED -> {
                // 자리는 이미 반환됐다.
            }
            default -> throw invalidState(booking, "결제가 시작됐거나 확정된 예약은 해제할 수 없습니다.");
        }
        return BookingView.of(booking, now);
    }

    /** 기한이 지난 선점이 아니면 아무것도 하지 않는다. */
    @Transactional
    void expire(String bookingId) {
        bookings.findForUpdate(bookingId)
                .filter(booking -> booking.isLapsedAt(now()))
                .ifPresent(this::expireLocked);
    }

    @Transactional
    int deleteExpiredIdempotencyKeys() {
        return idempotencyKeys.deleteExpired(Instant.now());
    }

    static ApiProblemException notFound() {
        return new ApiProblemException(ApiErrorCode.BOOKING_NOT_FOUND, "예약을 찾을 수 없습니다.");
    }

    static ApiProblemException linkNotFound() {
        return new ApiProblemException(ApiErrorCode.BOOKING_NOT_FOUND, "결제 링크를 찾을 수 없습니다.");
    }

    static ApiProblemException invalidState(Booking booking, String detail) {
        return new ApiProblemException(ApiErrorCode.INVALID_BOOKING_STATE, detail,
                Map.of("bookingStatus", booking.isLapsedAt(now()) ? BookingStatus.EXPIRED : booking.getStatus()));
    }

    static ApiProblemException expired(Booking booking) {
        return new ApiProblemException(ApiErrorCode.BOOKING_EXPIRED, "예약 기한이 지나 자리가 반환됐습니다.",
                Map.of("bookingStatus", BookingStatus.EXPIRED,
                        "nextAction", NextAction.of(booking, BookingStatus.EXPIRED)));
    }

    private static void requireNotExpired(Booking booking, Instant now) {
        if (booking.getStatus() == BookingStatus.EXPIRED || booking.isLapsedAt(now)) {
            throw expired(booking);
        }
    }

    /**
     * 토스 결제창에 넘길 주문을 만들고 재고 선점에 묶는다. 기한은 예약과 같다.
     *
     * @return 결제 의도 번호
     */
    private String openPayment(Booking booking) {
        // 시간을 등록할 때 이미 막지만, 등록한 뒤에 결제를 받을 수 없게 된 고객사도 있을 수 있다.
        String problem = merchants.canTakePayments(booking.getTenantId()) ? tossProperties.clientKeyProblem()
                : "tenant " + booking.getTenantId() + " has no payment account";
        if (problem != null) {
            log.error("Checkout is unavailable: {}", problem);
            throw new ApiProblemException(ApiErrorCode.PAYMENT_NOT_CONFIGURED,
                    "결제가 설정되지 않아 결제 링크를 만들 수 없습니다. 사업자에게 알려 주세요.");
        }
        String bookingId = booking.getBookingId();
        String productId = slots.findById(new BookableSlot.Key(booking.getTenantId(), booking.getSlotId()))
                .orElseThrow().getProductId();
        TossPaymentIntent intent = paymentIntents.save(TossPaymentIntent.builder()
                .intentId("TOSS-INTENT-" + IdGenerator.generateEventId()).orderId(IdGenerator.generateOrderId())
                .idempotencyKey("booking:" + bookingId).requestHash(HOLD_SOURCE).clientId(HOLD_SOURCE)
                .customerId(bookingId).productId(productId).quantity(booking.getQuantity())
                .amount(BigDecimal.valueOf(booking.getTotalPrice()).setScale(2)).currency("KRW")
                .paymentMethod("CREDIT_CARD").orderName(booking.getOfferingTitle())
                // 로그인하지 않은 고객이 결제한다. 토스 SDK의 비회원 값과 같다.
                .customerKey("ANONYMOUS").merchantId(booking.getTenantId())
                .inventoryReservationId(bookingId).status("READY").expiresAt(holdDeadline(booking))
                .build());
        holds.claim(bookingId, intent.getIntentId(), productId, bookingId, booking.getQuantity());
        return intent.getIntentId();
    }

    private static LocalDateTime holdDeadline(Booking booking) {
        return LocalDateTime.ofInstant(booking.getExpiresAt(), ZoneId.systemDefault());
    }

    private CreatedBooking replay(BookingCaller caller, BookingIdempotencyKey used, BookingRequest request) {
        Booking booking = bookings.findById(used.getBookingId()).orElseThrow();
        // 다른 AGENT 키가 우연히 같은 멱등키를 썼을 때 남의 예약을 돌려주지 않는다.
        if (!used.getRequestHash().equals(request.fingerprint()) || !caller.canSee(booking)) {
            throw new ApiProblemException(ApiErrorCode.IDEMPOTENCY_KEY_CONFLICT,
                    "이 Idempotency-Key는 다른 요청에 이미 쓰였습니다. 새 요청에는 새 키를 쓰세요.");
        }
        return new CreatedBooking(BookingView.asCreated(booking), true);
    }

    /** @return 총액 */
    private long checkOffer(SlotView offer, BookingRequest request) {
        if (request.quantity() > offer.maxQuantityPerBooking()) {
            throw new ApiProblemException(ApiErrorCode.VALIDATION_FAILED, "요청 값이 올바르지 않습니다.",
                    Map.of("errors", Map.of("quantity",
                            "이 시간은 한 번에 " + offer.maxQuantityPerBooking() + "개까지 예약할 수 있습니다.")));
        }
        if (offer.status() != SlotSalesStatus.OPEN) {
            throw new ApiProblemException(ApiErrorCode.SLOT_NOT_OPEN, "지금은 예약을 받지 않는 시간입니다.",
                    Map.of("nextAction", NextAction.startOver("다른 시간을 찾으세요.")));
        }
        long totalPrice = Math.multiplyExact(offer.unitPrice(), request.quantity());
        if (request.expectedTotal() != null && request.expectedTotal() != totalPrice) {
            throw new ApiProblemException(ApiErrorCode.PRICE_CHANGED,
                    "안내한 총액과 실제 가격이 다릅니다. 실제 총액은 " + totalPrice + "원입니다.",
                    Map.of("actualTotal", Map.of("amount", totalPrice, "currency", "KRW"),
                            "nextAction", NextAction.startOver("바뀐 금액을 고객에게 확인한 뒤 다시 예약하세요.")));
        }
        return totalPrice;
    }

    /** 같은 키의 선점은 차례로 센다. 한꺼번에 요청해도 상한을 넘지 않는다. */
    private void requireBelowUnpaidLimit(BookingCaller caller, Instant now) {
        bookings.lock("booking-api-key:" + caller.apiKeyId());
        if (bookings.countUnpaid(caller.apiKeyId(), now) >= caller.unpaidBookingLimit()) {
            throw new ApiProblemException(ApiErrorCode.ACTIVE_BOOKING_LIMIT,
                    "이 키로는 결제 전 예약을 " + caller.unpaidBookingLimit()
                            + "개까지 잡아 둘 수 있습니다. 먼저 잡은 예약을 결제하거나 해제하거나, 기한이 지나면 다시 예약할 수 있습니다.",
                    Map.of("nextAction", new NextAction(NextAction.Type.WAIT, NextAction.Actor.AGENT,
                            "지금은 예약을 더 받을 수 없습니다. 잠시 뒤에 다시 예약해 주세요.")));
        }
    }

    private ApiProblemException duplicate(BookingCaller caller, Booking existing) {
        Map<String, Object> properties = new HashMap<>();
        if (caller.canSee(existing)) {
            properties.put("existingBookingId", existing.getBookingId());
        }
        return new ApiProblemException(ApiErrorCode.DUPLICATE_ACTIVE_BOOKING,
                "이 고객은 같은 시간에 진행 중인 예약이 있습니다.", properties);
    }

    private void expireLocked(Booking booking) {
        freeHold(booking, "EXPIRED");
        booking.expire();
    }

    /** 자리를 반환한다. 결제창을 열어 둔 고객이 나중에 결제하지 못하도록 결제 의도부터 닫는다. */
    private void freeHold(Booking booking, String terminalStatus) {
        String bookingId = booking.getBookingId();
        if (booking.getPaymentIntentId() != null) {
            paymentIntentWriter.cancelReady(booking.getPaymentIntentId());
        }
        boolean freed = holds.releaseUnpaid(bookingId, terminalStatus)
                // 무료 예약은 확정하다가 실패하면 재고만 확정된 채 남을 수 있다. 돈이 없으므로 그대로 되돌린다.
                || (booking.isFree() && holds.compensate(bookingId));
        if (!freed) {
            throw new IllegalStateException("BOOKING_HOLD_NOT_RELEASABLE: " + bookingId);
        }
    }

    private String newBookingId() {
        return "bkg_" + randomText(ID_ALPHABET, ID_LENGTH);
    }

    private String randomText(String alphabet, int length) {
        StringBuilder text = new StringBuilder(length);
        random.ints(length, 0, alphabet.length()).forEach(index -> text.append(alphabet.charAt(index)));
        return text.toString();
    }

    /** DB가 보관하는 정밀도에 맞춰야 저장한 뒤 다시 읽은 응답이 처음 응답과 같다. */
    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
