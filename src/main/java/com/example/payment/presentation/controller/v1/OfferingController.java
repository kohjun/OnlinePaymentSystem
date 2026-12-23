package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCatalogService;
import com.example.payment.application.service.booking.BookingCatalogService.Registration;
import com.example.payment.domain.model.booking.BookableOffering;
import com.example.payment.infrastructure.security.apikey.ApiKeyPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/offerings")
@RequiredArgsConstructor
class OfferingController {

    private final BookingCatalogService catalog;
    private final StrictJsonReader json;

    @PutMapping("/{offeringId}")
    ResponseEntity<OfferingResponse> put(@AuthenticationPrincipal ApiKeyPrincipal key,
                                         @PathVariable String offeringId,
                                         @RequestBody byte[] body) {
        FieldErrors errors = new FieldErrors();
        errors.externalId("offeringId", offeringId);
        Registration<BookableOffering> saved = catalog.putOffering(key.tenantId(), offeringId,
                json.read(body, OfferingInput.class).toDefinition(errors));
        return ResponseEntity.status(saved.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(OfferingResponse.of(saved.value()));
    }
}
