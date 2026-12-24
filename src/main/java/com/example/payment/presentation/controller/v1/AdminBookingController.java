package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCaller;
import com.example.payment.application.service.booking.BookingCancellationService;
import com.example.payment.application.service.booking.BookingQuery;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.application.service.booking.BookingView;
import com.example.payment.application.service.booking.PageCursor;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import com.example.payment.infrastructure.security.SecurityAuditService;
import com.example.payment.infrastructure.tenancy.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 사업자가 예약 관리 화면에서 예약을 보고 취소 요청을 결정하는 주소. 화면만 쓰므로 v1 계약에는 넣지 않는다. API 키가 아니라
 * 관리자나 예약 담당자의 로그인으로 부른다. 관리자는 요청한 고객사를, 예약 담당자는 토큰에 적힌 고객사만 다룬다.
 */
@RestController
@RequestMapping("/api/admin/bookings")
@RequiredArgsConstructor
class AdminBookingController {

    private static final int PAGE_SIZE = 50;

    private final BookingService bookings;
    private final BookingCancellationService cancellations;
    private final StrictJsonReader json;
    private final AuthorizationGuard authorizationGuard;
    private final SecurityAuditService audit;

    record CancellationSummary(long awaitingApproval) {
    }

    @GetMapping
    BookingPageResponse list(@RequestParam(required = false) String slotId,
                             @RequestParam(required = false) String status,
                             @RequestParam(required = false) String cancellationStatus,
                             @RequestParam(required = false) String cursor) {
        BookingCaller operator = operator();
        FieldErrors errors = new FieldErrors();
        errors.externalId("slotId", slotId);
        BookingStatus bookingStatus = errors.choice("status", status, BookingStatus.class);
        CancellationStatus cancellation = errors.choice("cancellationStatus", cancellationStatus, CancellationStatus.class);
        PageCursor before = errors.cursor("cursor", cursor);
        errors.throwIfAny();
        return BookingPageResponse.of(bookings.list(operator,
                new BookingQuery(null, slotId, bookingStatus, cancellation, before, PAGE_SIZE)), true);
    }

    @GetMapping("/cancellations/summary")
    CancellationSummary summary() {
        return new CancellationSummary(cancellations.countAwaitingApproval(operator().tenantId()));
    }

    @PostMapping("/{bookingId}/cancellation/approve")
    BookingResponse approve(@PathVariable String bookingId) {
        BookingView booking = cancellations.approve(operator(), bookingId);
        audit.recordGranted("BOOKING_CANCELLATION_APPROVED", "BOOKING", bookingId);
        return BookingResponse.of(booking, true);
    }

    @PostMapping("/{bookingId}/cancellation/reject")
    BookingResponse reject(@PathVariable String bookingId, @RequestBody byte[] body) {
        BookingCaller operator = operator();
        String reason = json.read(body, CancellationInput.Rejection.class).validated().reason();
        BookingView booking = cancellations.reject(operator, bookingId, reason);
        audit.recordGranted("BOOKING_CANCELLATION_REJECTED", "BOOKING", bookingId);
        return BookingResponse.of(booking, true);
    }

    private BookingCaller operator() {
        authorizationGuard.requireBookingManager();
        return BookingCaller.operator(TenantContext.getTenantId(), authorizationGuard.currentPrincipal().userId());
    }
}
