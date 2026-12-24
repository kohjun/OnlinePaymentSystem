package com.example.payment.application.service;

import com.example.payment.infrastructure.tenancy.TenantContext;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** 같은 결제를 어느 경로에서 이어받아도 워크플로가 하나여야 한다. */
class CompleteReservationWorkflowIdTest {

    private final CompleteReservationIdempotencyService service = new CompleteReservationIdempotencyService(null, null, null);

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void oneIntentHasOneWorkflowWhoeverContinuesIt() {
        TenantContext.set("tenant-a", null, null);
        String fromCustomer = service.workflowId(request("INTENT-1", "tenant-a", "customer-key"));
        TenantContext.clear();

        assertEquals(fromCustomer, service.workflowId(request("INTENT-1", null, "recovery-key")));
        assertNotEquals(fromCustomer, service.workflowId(request("INTENT-2", "tenant-a", "customer-key")));
    }

    @Test
    void requestsWithoutAnIntentStaySeparatedByTenant() {
        TenantContext.set("tenant-a", null, null);
        String first = service.workflowId(request(null, "merchant", "key"));
        assertEquals(first, service.workflowId(request(null, "merchant", "key")));

        TenantContext.set("tenant-b", null, null);
        assertNotEquals(first, service.workflowId(request(null, "merchant", "key")));
    }

    private static CompleteReservationRequest request(String intentId, String merchantId, String idempotencyKey) {
        return CompleteReservationRequest.builder().idempotencyKey(idempotencyKey)
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .tossIntentId(intentId).merchantId(merchantId).build())
                .build();
    }
}
