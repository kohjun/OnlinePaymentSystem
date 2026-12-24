package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import com.example.payment.application.service.booking.BookingCaller;
import com.example.payment.application.service.booking.BookingQuery;
import com.example.payment.application.service.booking.BookingRequest;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.application.service.booking.BookingView;
import com.example.payment.application.service.booking.CreatedBooking;
import com.example.payment.application.service.booking.PageCursor;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
import com.example.payment.infrastructure.security.apikey.ApiKeyPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

@RestController
@RequestMapping("/api/v1/bookings")
@RequiredArgsConstructor
class BookingController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String IDEMPOTENCY_REPLAYED = "Idempotency-Replayed";

    private final BookingService bookings;
    private final StrictJsonReader json;

    @PostMapping
    ResponseEntity<BookingResponse> create(@AuthenticationPrincipal ApiKeyPrincipal key,
                                           @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
                                           @RequestBody byte[] body) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiProblemException(ApiErrorCode.IDEMPOTENCY_KEY_REQUIRED,
                    "Idempotency-Key 헤더가 필요합니다. 요청마다 새 값(UUID 권장)을 만들고, 다시 보낼 때는 같은 값을 쓰세요.");
        }
        FieldErrors errors = new FieldErrors();
        errors.idempotencyKey(IDEMPOTENCY_KEY, idempotencyKey);
        BookingRequest request = json.read(body, CreateBookingInput.class).toRequest(errors);
        CreatedBooking created = bookings.create(caller(key), idempotencyKey, request);
        ResponseEntity.BodyBuilder response = ResponseEntity
                .created(URI.create("/api/v1/bookings/" + created.booking().bookingId()));
        if (created.replayed()) {
            response.header(IDEMPOTENCY_REPLAYED, "true");
        }
        return response.body(respond(key, created.booking()));
    }

    @GetMapping
    BookingPageResponse list(@AuthenticationPrincipal ApiKeyPrincipal key,
                             @RequestParam(required = false) String customerReference,
                             @RequestParam(required = false) String slotId,
                             @RequestParam(required = false) String status,
                             @RequestParam(required = false) String cancellationStatus,
                             @RequestParam(required = false) String cursor,
                             @RequestParam(defaultValue = "20") Integer limit) {
        FieldErrors errors = new FieldErrors();
        errors.customerReference("customerReference", customerReference);
        errors.externalId("slotId", slotId);
        BookingStatus bookingStatus = errors.choice("status", status, BookingStatus.class);
        CancellationStatus cancellation = errors.choice("cancellationStatus", cancellationStatus, CancellationStatus.class);
        errors.range("limit", limit, 1, 50);
        PageCursor before = errors.cursor("cursor", cursor);
        errors.throwIfAny();
        if (cancellation != null) {
            // 취소 요청은 아직 받지 않으므로 취소 상태가 있는 예약이 없다.
            return new BookingPageResponse(List.of(), null);
        }
        return BookingPageResponse.of(bookings.list(caller(key),
                new BookingQuery(customerReference, slotId, bookingStatus, before, limit)), showsContact(key));
    }

    @GetMapping("/{bookingId}")
    BookingResponse get(@AuthenticationPrincipal ApiKeyPrincipal key, @PathVariable String bookingId) {
        return respond(key, bookings.get(caller(key), bookingId));
    }

    @PostMapping("/{bookingId}/checkout")
    BookingResponse createCheckout(@AuthenticationPrincipal ApiKeyPrincipal key, @PathVariable String bookingId) {
        return respond(key, bookings.createCheckout(caller(key), bookingId));
    }

    @PostMapping("/{bookingId}/release")
    BookingResponse release(@AuthenticationPrincipal ApiKeyPrincipal key, @PathVariable String bookingId) {
        return respond(key, bookings.release(caller(key), bookingId));
    }

    private BookingResponse respond(ApiKeyPrincipal key, BookingView booking) {
        return BookingResponse.of(booking, showsContact(key));
    }

    private boolean showsContact(ApiKeyPrincipal key) {
        return key.kind() == ApiKeyKind.SERVER;
    }

    private BookingCaller caller(ApiKeyPrincipal key) {
        return new BookingCaller(key.tenantId(), key.apiKeyId(), key.kind() == ApiKeyKind.AGENT);
    }
}
