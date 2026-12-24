package com.example.payment.application.service.booking;

import com.example.payment.application.service.InventoryHoldService.InsufficientInventoryException;
import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
import com.example.payment.domain.repository.BookingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 자리 선점, 결제 링크, 조회, 해제, 만료. 돈은 움직이지 않는다. 확정된 예약의 취소는 {@link BookingCancellationService}가 한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookingService {

    private static final int HOLD_ATTEMPTS = 3;
    private static final long HOLD_RETRY_DELAY_MS = 50;
    private static final int EXPIRY_BATCH = 100;
    /** 첫 페이지의 시작점. 모든 예약보다 뒤다. */
    private static final PageCursor NEWEST = new PageCursor(Instant.parse("9999-01-01T00:00:00Z"), "");

    private final BookingRepository bookings;
    private final BookingWriter writer;

    /** @param next 다음 페이지가 없으면 null */
    public record BookingPage(List<BookingView> items, PageCursor next) {
    }

    public CreatedBooking create(BookingCaller caller, String idempotencyKey, BookingRequest request) {
        return hold(caller, Objects.requireNonNull(idempotencyKey), request);
    }

    /**
     * 멱등키가 없는 MCP의 예약. 이 고객이 같은 수량과 금액으로 이미 진행 중인 예약이 있으면 새로 만들지 않고 그 예약을 돌려준다.
     */
    public BookingView createOrResume(BookingCaller caller, BookingRequest request) {
        BookingView booking = hold(caller, null, request).booking();
        // 찾는 사이에 기한이 지났으면 그 선점을 풀고 새로 잡는다.
        return booking.status() == BookingStatus.EXPIRED ? hold(caller, null, request).booking() : booking;
    }

    private CreatedBooking hold(BookingCaller caller, String idempotencyKey, BookingRequest request) {
        // 만료 작업을 기다리지 않고 이 시간에 묶인 지난 선점부터 푼다. 같은 고객이 만료 직후 다시 예약할 수 있어야 한다.
        expireEach(bookings.findLapsedInSlot(caller.tenantId(), request.slotId(), Instant.now()));
        for (int attempt = 1; ; attempt++) {
            try {
                return writer.create(caller, idempotencyKey, request);
            } catch (InsufficientInventoryException shortage) {
                int available = writer.settledAvailability(caller.tenantId(), request.slotId());
                if (available < request.quantity()) {
                    throw soldOut(available, request.quantity());
                }
                // DB에는 자리가 있는데 Redis만 모자란다. 다른 요청이 선점하는 중이거나 반환이 아직 반영되지 않은 것이라 매진이 아니다.
                if (attempt == HOLD_ATTEMPTS || !pause(HOLD_RETRY_DELAY_MS * attempt)) {
                    log.warn("Redis stock is behind the database: slotId={}, available={}", request.slotId(), available);
                    throw new ApiProblemException(ApiErrorCode.RESERVATION_INFRASTRUCTURE_UNAVAILABLE,
                            "재고를 맞추고 있습니다. 잠시 뒤 같은 요청을 다시 보내세요.");
                }
            }
        }
    }

    public BookingView get(BookingCaller caller, String bookingId) {
        return bookings.findByTenantIdAndBookingId(caller.tenantId(), bookingId)
                .filter(caller::canSee)
                .map(booking -> BookingView.of(booking, Instant.now()))
                .orElseThrow(BookingWriter::notFound);
    }

    public BookingPage list(BookingCaller caller, BookingQuery query) {
        Instant now = Instant.now();
        PageCursor before = Objects.requireNonNullElse(query.cursor(), NEWEST);
        List<Booking> rows = bookings.findPage(caller.tenantId(), caller.ownBookingsOnly() ? caller.apiKeyId() : "",
                Objects.requireNonNullElse(query.customerReference(), ""),
                Objects.requireNonNullElse(query.slotId(), ""),
                query.status() == null, Objects.requireNonNullElse(query.status(), BookingStatus.HELD),
                query.cancellationStatus() == null,
                Objects.requireNonNullElse(query.cancellationStatus(), CancellationStatus.AWAITING_APPROVAL), now,
                before.time(), before.id(), Limit.of(query.limit() + 1));
        List<BookingView> items = rows.stream().limit(query.limit()).map(row -> BookingView.of(row, now)).toList();
        BookingView last = rows.size() > query.limit() ? items.get(items.size() - 1) : null;
        return new BookingPage(items, last != null ? new PageCursor(last.createdAt(), last.bookingId()) : null);
    }

    public BookingView createCheckout(BookingCaller caller, String bookingId) {
        return writer.createCheckout(caller, bookingId);
    }

    public BookingView release(BookingCaller caller, String bookingId) {
        return writer.release(caller, bookingId);
    }

    /** 기한이 지난 선점의 자리를 모두 반환한다. */
    public void expireLapsed() {
        Instant now = Instant.now();
        String lastBookingId = "";
        List<String> batch;
        do {
            batch = bookings.findLapsed(now, lastBookingId, Limit.of(EXPIRY_BATCH));
            expireEach(batch);
            lastBookingId = batch.isEmpty() ? "" : batch.get(batch.size() - 1);
        } while (batch.size() == EXPIRY_BATCH);
    }

    public void deleteExpiredIdempotencyKeys() {
        writer.deleteExpiredIdempotencyKeys();
    }

    /** 하나가 실패해도 나머지는 계속한다. 실패한 예약은 다음 주기에 다시 시도한다. */
    private void expireEach(List<String> bookingIds) {
        for (String bookingId : bookingIds) {
            try {
                writer.expire(bookingId);
            } catch (RuntimeException failure) {
                log.error("Booking expiry failed: bookingId={}", bookingId, failure);
            }
        }
    }

    private ApiProblemException soldOut(int available, int quantity) {
        return new ApiProblemException(ApiErrorCode.SOLD_OUT,
                available == 0 ? "남은 자리가 없습니다."
                        : "남은 자리가 " + available + "개라 " + quantity + "개를 예약할 수 없습니다.",
                Map.of("availableQuantity", available, "nextAction", NextAction.startOver(
                        available == 0 ? "다른 시간을 찾으세요." : "수량을 줄이거나 다른 시간을 찾으세요.")));
    }

    /** @return 기다리는 중에 중단 요청을 받았으면 false */
    private boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
