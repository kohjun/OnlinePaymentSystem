package com.example.payment.application.service;

import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;

public interface CompleteReservationGateway {
    CompleteReservationResponse processCompleteReservation(CompleteReservationRequest request);

    CompleteReservationResponse getWorkflowStatus(String workflowId);

    /** 결제사 상태를 바로 다시 조회하게 하고, 잠깐 기다려 그 결과를 돌려준다. */
    default CompleteReservationResponse recheckPayment(String workflowId) {
        return getWorkflowStatus(workflowId);
    }
}
