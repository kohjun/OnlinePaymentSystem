package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCatalogService;
import com.example.payment.application.service.booking.BookingCatalogService.Registration;
import com.example.payment.application.service.booking.SlotCursor;
import com.example.payment.application.service.booking.SlotQuery;
import com.example.payment.application.service.booking.SlotView;
import com.example.payment.infrastructure.security.apikey.ApiKeyPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/slots")
@RequiredArgsConstructor
class SlotController {

    private static final Duration DEFAULT_PERIOD = Duration.ofDays(30);
    private static final Duration MAX_PERIOD = Duration.ofDays(90);
    private static final int MAX_QUERY_LENGTH = 100;
    private static final int MAX_CURSOR_LENGTH = 512;

    private final BookingCatalogService catalog;
    private final StrictJsonReader json;

    @GetMapping
    SlotPageResponse list(@AuthenticationPrincipal ApiKeyPrincipal key,
                          @RequestParam(required = false) String offeringId,
                          @RequestParam(required = false) String q,
                          @RequestParam(required = false) String from,
                          @RequestParam(required = false) String to,
                          @RequestParam(defaultValue = "1") Integer minAvailable,
                          @RequestParam(required = false) String cursor,
                          @RequestParam(defaultValue = "20") Integer limit) {
        FieldErrors errors = new FieldErrors();
        errors.externalId("offeringId", offeringId);
        errors.nonBlankText("q", q, MAX_QUERY_LENGTH);
        errors.range("minAvailable", minAvailable, 1, 100);
        errors.range("limit", limit, 1, 50);
        Instant start = from != null ? errors.time("from", from) : Instant.now();
        Instant end = to != null ? errors.time("to", to) : start != null ? start.plus(DEFAULT_PERIOD) : null;
        if (start != null && end != null && (end.isBefore(start) || end.isAfter(start.plus(MAX_PERIOD)))) {
            errors.add("to", "from보다 앞설 수 없고 from에서 90일까지 지정할 수 있습니다.");
        }
        SlotCursor after = cursor(cursor, errors);
        errors.throwIfAny();
        return SlotPageResponse.of(catalog.bookableSlots(key.tenantId(),
                new SlotQuery(offeringId, q, start, end, minAvailable, after, limit)));
    }

    @GetMapping("/{slotId}")
    SlotResponse get(@AuthenticationPrincipal ApiKeyPrincipal key, @PathVariable String slotId) {
        return SlotResponse.of(catalog.slot(key.tenantId(), slotId));
    }

    /** 정원제 시간에는 좌석이 없다. 지정 좌석을 등록할 수 있게 되면 여기서 좌석을 돌려준다. */
    @GetMapping("/{slotId}/units")
    Map<String, List<Object>> units(@AuthenticationPrincipal ApiKeyPrincipal key, @PathVariable String slotId) {
        catalog.slot(key.tenantId(), slotId);
        return Map.of("items", List.of());
    }

    @PutMapping("/{slotId}")
    ResponseEntity<SlotResponse> put(@AuthenticationPrincipal ApiKeyPrincipal key,
                                     @PathVariable String slotId,
                                     @RequestBody byte[] body) {
        FieldErrors errors = new FieldErrors();
        errors.externalId("slotId", slotId);
        Registration<SlotView> saved = catalog.putSlot(key.tenantId(), slotId,
                json.read(body, SlotInput.class).toDefinition(errors));
        return ResponseEntity.status(saved.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(SlotResponse.of(saved.value()));
    }

    /** 커서는 불투명한 값이지만 누구나 고쳐 보낼 수 있으므로, 안에 든 시각과 식별자도 다른 입력처럼 검사한다. */
    private SlotCursor cursor(String encoded, FieldErrors errors) {
        if (encoded == null) {
            return null;
        }
        SlotCursor decoded = encoded.length() > MAX_CURSOR_LENGTH ? null : SlotCursor.decode(encoded)
                .filter(value -> FieldErrors.isExternalId(value.slotId()) && FieldErrors.isSupported(value.startsAt()))
                .orElse(null);
        if (decoded == null) {
            errors.add("cursor", "이전 응답의 nextCursor를 그대로 보내세요.");
        }
        return decoded;
    }
}
