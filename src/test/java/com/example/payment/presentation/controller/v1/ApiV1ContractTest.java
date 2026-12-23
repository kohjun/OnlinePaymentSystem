package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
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

    private void assertFields(String schema, Class<? extends Record> type) {
        assertEquals(new TreeSet<>(((Map<String, ?>) at(schema(schema), "properties")).keySet()),
                Arrays.stream(type.getRecordComponents()).map(component -> component.getName())
                        .collect(Collectors.toCollection(TreeSet::new)), schema);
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
