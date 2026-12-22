package com.example.payment.presentation.controller;

import com.example.payment.application.service.PaymentProcessingService;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.security.AuthorizationGuard;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class PaymentControllerTest {

    @Test
    void healthTellsTheStorefrontWhetherVirtualAccountIsOffered() {
        TossPaymentsProperties properties = new TossPaymentsProperties();
        PaymentController controller = new PaymentController(
                mock(PaymentProcessingService.class), properties, mock(AuthorizationGuard.class));

        assertEquals(false, controller.healthCheck().getBody().get("virtualAccountEnabled"));

        properties.setVirtualAccountEnabled(true);
        assertEquals(true, controller.healthCheck().getBody().get("virtualAccountEnabled"));
    }
}
