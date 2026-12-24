package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCatalogService;
import com.example.payment.application.service.booking.BookingCatalogService.Registration;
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

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/slots")
@RequiredArgsConstructor
class SlotController {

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
        errors.nonBlankText("q", q, SlotSearch.MAX_QUERY_LENGTH);
        errors.range("minAvailable", minAvailable, 1, SlotSearch.MAX_PARTY_SIZE);
        errors.range("limit", limit, 1, 50);
        return SlotPageResponse.of(catalog.bookableSlots(key.tenantId(),
                SlotSearch.query(errors, offeringId, q, from, to, minAvailable, cursor, limit)));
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
}
