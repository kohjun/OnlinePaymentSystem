package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.NextAction;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 구현이 docs/api/v1/openapi.yaml에서 벗어나면 실패한다. */
class ApiV1ContractTest {

    private static final Pattern SCOPE = Pattern.compile("`([a-z]+:[a-z]+)`");

    private final Map<String, Object> contract = load();

    @Test
    void inputAndResponseFieldsMatchTheContract() {
        assertFields("OfferingInput", OfferingInput.class);
        assertFields("Offering", OfferingResponse.class);
        assertFields("SlotInput", SlotInput.class);
        assertFields("Slot", SlotResponse.class);
        assertFields("SlotPage", SlotPageResponse.class);
        assertFields("Money", Money.class);
        assertFields("CreateBookingRequest", CreateBookingInput.class);
        assertFields("BookingPage", BookingPageResponse.class);
        assertFields("NextAction", NextAction.class);
        assertFields("CancellationRequest", CancellationInput.class);
        assertFields("Cancellation", BookingResponse.Cancellation.class);
        // 지정 좌석은 나중에 채운다.
        assertFields("Booking", BookingResponse.class, "units");
    }

    @Test
    void enumsMatchTheContract() {
        assertEnum(schema("BookingStatus"), BookingStatus.class);
        assertEnum(schema("CancellationStatus"), CancellationStatus.class);
        assertEnum((Map<String, Object>) at(schema("NextAction"), "properties", "type"), NextAction.Type.class);
        assertEnum((Map<String, Object>) at(schema("NextAction"), "properties", "actor"), NextAction.Actor.class);
    }

    @ParameterizedTest
    @EnumSource(ApiErrorCode.class)
    void everyErrorCodeIsInTheContract(ApiErrorCode code) {
        assertTrue(((List<?>) at(schema("ErrorCode"), "enum")).contains(code.name()));
    }

    @Test
    void scopesMatchTheContract() {
        String description = (String) at(contract, "components", "securitySchemes", "apiKey", "description");

        Set<String> documented = SCOPE.matcher(description).results().map(match -> match.group(1))
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(documented, Arrays.stream(ApiScope.values()).map(ApiScope::value)
                .collect(Collectors.toCollection(TreeSet::new)));
        assertEquals(Set.of(ApiScope.CATALOG_WRITE, ApiScope.CANCELLATIONS_APPROVE),
                Arrays.stream(ApiScope.values()).filter(scope -> !scope.allowedFor(ApiKeyKind.AGENT))
                        .collect(Collectors.toSet()));
    }

    private void assertFields(String schema, Class<? extends Record> type, String... notImplemented) {
        Set<String> implemented = new TreeSet<>(((Map<String, ?>) at(schema(schema), "properties")).keySet());
        assertTrue(implemented.containsAll(Set.of(notImplemented)), schema);
        implemented.removeAll(Set.of(notImplemented));
        assertEquals(implemented, Arrays.stream(type.getRecordComponents()).map(component -> component.getName())
                .collect(Collectors.toCollection(TreeSet::new)), schema);
    }

    private void assertEnum(Map<String, Object> schema, Class<? extends Enum<?>> type) {
        assertEquals(schema.get("enum"), Arrays.stream(type.getEnumConstants()).map(Enum::name).toList());
    }

    private Map<String, Object> schema(String name) {
        return (Map<String, Object>) at(contract, "components", "schemas", name);
    }

    private static Object at(Map<String, Object> node, String... path) {
        Object current = node;
        for (String key : path) {
            current = ((Map<?, ?>) current).get(key);
        }
        return current;
    }

    private static Map<String, Object> load() {
        try {
            return new Yaml().load(Files.readString(Path.of("docs/api/v1/openapi.yaml")));
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }
}
