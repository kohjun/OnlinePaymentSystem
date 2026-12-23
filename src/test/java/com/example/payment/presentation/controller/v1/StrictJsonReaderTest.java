package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiProblemException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StrictJsonReaderTest {

    // 마켓 매퍼처럼 느슨한 설정에서 출발해도 엄격해져야 한다.
    private final StrictJsonReader reader = new StrictJsonReader(JsonMapper.builderWithJackson2Defaults()
            .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build());

    @Test
    void readsAWellFormedBody() {
        SlotInput input = read("{\"capacity\": 4, \"unitPrice\": {\"amount\": 35000, \"currency\": \"KRW\"}}");

        assertEquals(4, input.capacity());
        assertEquals(35000L, input.unitPrice().amount());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"capcity\": 4}                                  | capcity",
            "{\"unitPrice\": {\"amount\": 1, \"unit\": \"KRW\"}} | unitPrice.unit",
            "{\"capacity\": \"4\"}                             | capacity",
            "{\"capacity\": 4.9}                               | capacity",
            "{\"capacity\": 99999999999}                       | capacity",
            "{\"offeringId\": 7}                               | offeringId",
            "{\"startsAt\": 1799470800}                        | startsAt",
            "{\"seating\": \"general\"}                        | seating",
            "{\"seating\": 0}                                  | seating",
            "{\"seating\": \"\"}                               | seating",
            "{\"capacity\": \"\"}                              | capacity",
            "{\"unitPrice\": \"\"}                             | unitPrice",
            "{\"unitPrice\": []}                             | unitPrice",
            "{\"offeringId\": [\"pottery\"]}                 | offeringId",
            "{\"units\": [{\"unitId\": true}]}                 | units.0.unitId"})
    void rejectsValuesTheContractDoesNotDefine(String body, String field) {
        ApiProblemException failure = assertThrows(ApiProblemException.class, () -> read(body));

        assertEquals("VALIDATION_FAILED", failure.code().name());
        assertEquals(java.util.Set.of(field), ((Map<?, ?>) failure.properties().get("errors")).keySet());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "\"text\"", "{", "{\"capacity\": 4", "{\"capacity\": 4,}",
            "{\"capacity\": 4} {}", "{\"capacity\": 4, \"capacity\": 5}"})
    void rejectsBodiesThatAreNotOneJsonObject(String body) {
        ApiProblemException failure = assertThrows(ApiProblemException.class, () -> read(body));

        assertEquals("MALFORMED_REQUEST_BODY", failure.code().name());
    }

    private SlotInput read(String body) {
        return reader.read(body.getBytes(StandardCharsets.UTF_8), SlotInput.class);
    }
}
