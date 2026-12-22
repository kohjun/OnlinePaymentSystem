package com.example.payment.presentation.controller;

import com.example.payment.application.service.CheckoutPricingService;
import com.example.payment.application.service.CompleteReservationGateway;
import com.example.payment.application.service.ReservationOrchestrator;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import com.example.payment.infrastructure.util.RateLimiter;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.request.ReservationOnlyRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReservationControllerExposureTest {

    @Mock
    private ReservationOrchestrator reservationOrchestrator;
    @Mock
    private CompleteReservationGateway completeReservationGateway;
    @Mock
    private RateLimiter rateLimiter;
    @Mock
    private CheckoutPricingService checkoutPricingService;
    @Mock
    private AuthorizationGuard authorizationGuard;
    @Spy
    private TossPaymentsProperties tossPaymentsProperties = new TossPaymentsProperties();

    @InjectMocks
    private ReservationController controller;

    @BeforeEach
    void disableLegacyMutationApi() {
        ReflectionTestUtils.setField(controller, "legacyReservationApiEnabled", false);
    }

    @Test
    void directInventoryReservationIsGoneBeforeIdentityOrInventoryIsTouched() {
        ReservationOnlyRequest request = ReservationOnlyRequest.builder()
                .productId("PRODUCT-1")
                .customerId("spoofed-customer")
                .quantity(1)
                .clientId("legacy-client")
                .build();

        var response = controller.reserveInventory(request);

        assertEquals(HttpStatus.GONE, response.getStatusCode());
        assertEquals("DIRECT_RESERVATION_DISABLED", response.getBody().getErrorCode());
        verifyNoInteractions(authorizationGuard, reservationOrchestrator, rateLimiter);
    }

    @Test
    void directReservationCancellationIsGoneBeforeOwnershipLookup() {
        var response = controller.cancelReservation("RESERVATION-1", "spoofed-customer", "cancel");

        assertEquals(HttpStatus.GONE, response.getStatusCode());
        verifyNoInteractions(authorizationGuard, reservationOrchestrator);
    }

    @Test
    void directCompleteRejectsDisabledVirtualAccountBeforeStartingTheSaga() {
        ReflectionTestUtils.setField(controller, "publicCompleteEnabled", true);

        var response = controller.createCompleteReservation(completeRequest(" virtual_account "));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("VIRTUAL_ACCOUNT_DISABLED", response.getBody().getErrorCode());
        verifyNoInteractions(completeReservationGateway, reservationOrchestrator);
    }

    @Test
    void directCompleteAcceptsVirtualAccountWhenEnabled() {
        ReflectionTestUtils.setField(controller, "publicCompleteEnabled", true);
        tossPaymentsProperties.setVirtualAccountEnabled(true);
        when(rateLimiter.allowRequest(any())).thenReturn(true);
        when(completeReservationGateway.processCompleteReservation(any()))
                .thenReturn(CompleteReservationResponse.builder().status("PENDING").build());

        var response = controller.createCompleteReservation(completeRequest("VIRTUAL_ACCOUNT"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    private CompleteReservationRequest completeRequest(String paymentMethod) {
        return CompleteReservationRequest.builder()
                .productId("PRODUCT-1")
                .quantity(1)
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder().paymentMethod(paymentMethod).build())
                .build();
    }
}
