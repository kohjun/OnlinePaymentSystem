package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCatalogService;
import com.example.payment.application.service.booking.BookingCatalogService.SlotPage;
import com.example.payment.application.service.booking.EditConflictException;
import com.example.payment.application.service.booking.PageCursor;
import com.example.payment.application.service.booking.SlotView;
import com.example.payment.domain.model.booking.BookableOffering;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import com.example.payment.infrastructure.security.SecurityAuditService;
import com.example.payment.infrastructure.tenancy.TenantContext;
import com.example.payment.presentation.error.ApiProblems;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

/**
 * 사업자가 예약 관리 화면에서 예약 상품과 시간을 등록하고 바꾸는 주소. 부르는 사람과 고객사는
 * {@link AdminBookingController}와 같고, 등록 규칙은 v1의 PUT과 같다. 고칠 때는 화면이 본 {@code updatedAt}을 함께
 * 보내야 한다.
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
class AdminCatalogController {

    private static final int PAGE_SIZE = 50;

    private final BookingCatalogService catalog;
    private final StrictJsonReader json;
    private final AuthorizationGuard authorizationGuard;
    private final SecurityAuditService audit;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Offering(String offeringId, String title, String description, String updatedAt) {

        private static Offering of(BookableOffering offering) {
            return new Offering(offering.getOfferingId(), offering.getTitle(), offering.getDescription(),
                    offering.getUpdatedAt().toString());
        }
    }

    /** @param status 판매 마감이 지났어도 사업자가 등록한 값 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Slot(String slotId, String offeringId, String title, String startsAt, String endsAt, String timeZone,
                SlotSalesStatus status, Money unitPrice, int capacity, int availableQuantity, int maxQuantityPerBooking,
                String salesEndAt, String refundableUntil, String updatedAt) {

        private static Slot of(SlotView slot) {
            ZoneId zone = ZoneId.of(slot.timeZone());
            return new Slot(slot.slotId(), slot.offeringId(), slot.title(), Times.format(slot.startsAt(), zone),
                    Times.format(slot.endsAt(), zone), slot.timeZone(), slot.salesStatus(), Money.krw(slot.unitPrice()),
                    slot.capacity(), slot.availableQuantity(), slot.maxQuantityPerBooking(),
                    Times.format(slot.salesEndAt(), zone), Times.format(slot.refundableUntil(), zone),
                    slot.updatedAt().toString());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Slots(List<Slot> items, String nextCursor) {
    }

    @GetMapping("/offerings")
    List<Offering> offerings() {
        return catalog.offerings(tenant()).stream().map(Offering::of).toList();
    }

    @PutMapping("/offerings/{offeringId}")
    Offering putOffering(@PathVariable String offeringId, @RequestParam(required = false) String updatedAt,
                         @RequestBody byte[] body) {
        String tenantId = tenant();
        FieldErrors errors = new FieldErrors();
        errors.externalId("offeringId", offeringId);
        Instant seen = errors.time("updatedAt", updatedAt);
        BookableOffering saved = catalog.editOffering(tenantId, offeringId,
                json.read(body, OfferingInput.class).toDefinition(errors), seen);
        audit.recordGranted("BOOKING_OFFERING_SAVED", "BOOKING_OFFERING", offeringId);
        return Offering.of(saved);
    }

    /** 시작 시각이 {@code from} 이후인 시간. 판매를 멈췄거나 매진됐거나 지난 시간도 나온다. */
    @GetMapping("/slots")
    Slots slots(@RequestParam(required = false) String offeringId, @RequestParam(required = false) String from,
                @RequestParam(required = false) String cursor) {
        String tenantId = tenant();
        FieldErrors errors = new FieldErrors();
        errors.externalId("offeringId", offeringId);
        Instant start = errors.time("from", errors.required("from", from));
        PageCursor after = errors.cursor("cursor", cursor);
        errors.throwIfAny();
        SlotPage page = catalog.registeredSlots(tenantId, offeringId,
                after != null ? after : new PageCursor(start, ""), PAGE_SIZE);
        return new Slots(page.items().stream().map(Slot::of).toList(),
                page.next() != null ? page.next().encode() : null);
    }

    @PutMapping("/slots/{slotId}")
    Slot putSlot(@PathVariable String slotId, @RequestParam(required = false) String updatedAt,
                 @RequestBody byte[] body) {
        String tenantId = tenant();
        FieldErrors errors = new FieldErrors();
        errors.externalId("slotId", slotId);
        Instant seen = errors.time("updatedAt", updatedAt);
        SlotView saved = catalog.editSlot(tenantId, slotId, json.read(body, SlotInput.class).toDefinition(errors), seen);
        audit.recordGranted("BOOKING_SLOT_SAVED", "BOOKING_SLOT", slotId);
        return Slot.of(saved);
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> editConflict(EditConflictException failure) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(ApiProblems.of(HttpStatus.CONFLICT, "EDIT_CONFLICT", failure.getMessage(), false));
    }

    private String tenant() {
        authorizationGuard.requireBookingManager();
        return TenantContext.getTenantId();
    }
}
