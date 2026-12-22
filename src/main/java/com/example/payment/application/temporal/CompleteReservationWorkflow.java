package com.example.payment.application.temporal;

import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

@WorkflowInterface
public interface CompleteReservationWorkflow {

    @WorkflowMethod
    CompleteReservationResponse process(CompleteReservationRequest request);

    /** 결제사 상태가 바뀌었다는 웹훅을 받았거나 구매자가 취소를 요청했다. 다음 타이머를 기다리지 않고 바로 조회한다. */
    @SignalMethod
    void recheckPayment();

    @QueryMethod
    CompleteReservationResponse getResult();

    @QueryMethod
    String getStatus();
}
