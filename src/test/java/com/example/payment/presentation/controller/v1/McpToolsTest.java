package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCancellationService;
import com.example.payment.application.service.booking.BookingCatalogService;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.domain.model.api.ApiKeyKind;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.SecurityAuditService;
import com.example.payment.infrastructure.security.apikey.ApiKeyCallLimiter;
import com.example.payment.infrastructure.security.apikey.ApiKeyLimits;
import com.example.payment.infrastructure.security.apikey.ApiKeyPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.ProblemDetailJacksonMixin;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 에이전트가 읽는 도구 설명(docs/api/v1/mcp-tools.json)과 실제 동작이 어긋나면 실패한다. */
class McpToolsTest {

    private static final String BOOKING_ID = "bkg_" + "0".repeat(26);

    private final JsonMapper json = JsonMapper.builder()
            .addMixIn(ProblemDetail.class, ProblemDetailJacksonMixin.class).build();
    private final BookingCatalogService catalog = mock(BookingCatalogService.class);
    private final BookingService bookings = mock(BookingService.class);
    private final BookingCancellationService cancellations = mock(BookingCancellationService.class);
    private final SecurityAuditService audit = mock(SecurityAuditService.class);
    private final List<Map<String, Object>> documented = documented();
    private McpTools tools;

    @BeforeEach
    void createTools() throws IOException {
        tools = new McpTools(catalog, bookings, cancellations, mock(ApiKeyCallLimiter.class), audit,
                new StrictJsonReader(json), json);
        signIn(EnumSet.allOf(ApiScope.class));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void clientsReceiveTheDocumentedToolsWithoutTheDesignNotes() {
        assertEquals(6, tools.definitions().size());
        List<Map<String, Object>> published = documented.stream().map(HashMap::new).map(tool -> {
            tool.remove("_meta");
            return (Map<String, Object>) tool;
        }).toList();

        assertEquals(published, tools.definitions());
        assertEquals(names(documented), new TreeSet<>(tools.tools().keySet()));
    }

    @Test
    void argumentsAndScopesMatchTheDocuments() throws IOException {
        Map<String, Object> paths = child(new Yaml().load(Files.readString(Path.of("docs/api/v1/openapi.yaml"))), "paths");
        Map<String, String> restDescriptions = paths.values().stream()
                .flatMap(path -> ((Map<?, ?>) path).values().stream())
                .filter(operation -> operation instanceof Map<?, ?> fields && fields.containsKey("operationId"))
                .map(operation -> (Map<String, Object>) operation)
                .collect(Collectors.toMap(operation -> (String) operation.get("operationId"),
                        operation -> (String) operation.get("description")));
        for (Map<String, Object> tool : documented) {
            String name = (String) tool.get("name");
            McpTools.Tool implemented = tools.tools().get(name);
            Map<String, Object> notes = child(tool, "_meta");

            assertEquals(new TreeSet<>(child(child(tool, "inputSchema"), "properties").keySet()),
                    Arrays.stream(implemented.arguments().getRecordComponents()).map(component -> component.getName())
                            .collect(Collectors.toCollection(TreeSet::new)), name);
            assertEquals(notes.get("scope"), implemented.scope().value(), name);
            for (String operation : (List<String>) notes.get("operations")) {
                assertTrue(restDescriptions.get(operation).contains("`" + notes.get("scope") + "`"), name + " " + operation);
            }
        }
    }

    @Test
    void missingRequiredArgumentsAreAllReportedAtOnce() {
        for (Map<String, Object> tool : documented) {
            List<String> required = (List<String>) child(tool, "inputSchema").get("required");
            if (required != null) {
                assertEquals(new TreeSet<>(required), errors(tools.call((String) tool.get("name"), null)).keySet());
            }
        }
        verifyNoInteractions(bookings, cancellations);
    }

    @Test
    void documentedLimitsAreTheLimitsInForce() {
        int checked = 0;
        for (Map<String, Object> tool : documented) {
            String name = (String) tool.get("name");
            for (Map.Entry<String, Object> property : child(child(tool, "inputSchema"), "properties").entrySet()) {
                Map<String, Object> schema = (Map<String, Object>) property.getValue();
                String field = property.getKey();
                if (schema.containsKey("minimum")) {
                    checked += assertLimit(name, field, schema.get("minimum"), (Integer) schema.get("minimum") - 1);
                }
                if (schema.containsKey("maximum")) {
                    checked += assertLimit(name, field, schema.get("maximum"), (Integer) schema.get("maximum") + 1);
                }
                if (schema.containsKey("maxLength")) {
                    int length = (Integer) schema.get("maxLength");
                    checked += assertLimit(name, field, "a".repeat(length), "a".repeat(length + 1));
                }
                if (schema.containsKey("pattern")) {
                    checked += assertLimit(name, field, BOOKING_ID, BOOKING_ID + "0");
                }
            }
        }
        assertEquals(15, checked);
    }

    @Test
    void argumentsOfTheWrongShapeAreRefusedInsteadOfGuessed() {
        assertEquals(Set.of("qty"), errors(tools.call("create_booking", Map.of("qty", 2))).keySet());
        assertEquals(Set.of("quantity"), errors(tools.call("create_booking", Map.of("quantity", "2"))).keySet());
        assertEquals(Set.of("quantity"), errors(tools.call("create_booking", Map.of("quantity", 2.5))).keySet());
        assertEquals(Set.of("bookingId"), errors(tools.call("get_booking", Map.of("bookingId", 1))).keySet());
        assertTrue(errors(tools.call("create_booking", Map.of("unitIds", List.of("A-1")))).containsKey("unitIds"));
        assertTrue(errors(tools.call("search_slots", Map.of("from", "2027-01-09"))).containsKey("from"));
        assertTrue(errors(tools.call("search_slots", Map.of("cursor", "x"))).containsKey("cursor"));
        verifyNoInteractions(bookings, catalog);
    }

    @Test
    void toolsNeedTheirScopeAndApprovalIncludesRequesting() {
        for (Map<String, Object> tool : documented) {
            String name = (String) tool.get("name");
            ApiScope required = tools.tools().get(name).scope();
            signIn(EnumSet.complementOf(EnumSet.of(required, ApiScope.CANCELLATIONS_APPROVE)));

            Map<String, Object> problem = problem(tools.call(name, Map.of()));

            assertEquals("ACCESS_DENIED", problem.get("code"), name);
            assertEquals(required.value(), problem.get("requiredScope"), name);
            verify(audit).recordDenied(eq("API_SCOPE"), eq("API"), eq("/mcp " + name), any());
        }
        signIn(EnumSet.of(ApiScope.CANCELLATIONS_APPROVE));
        assertEquals("VALIDATION_FAILED", problem(tools.call("request_cancellation", Map.of())).get("code"));
        verifyNoInteractions(bookings, catalog, cancellations);
    }

    @Test
    void failuresInsideTheServerDoNotLeakTheirCause() {
        when(bookings.get(any(), any())).thenThrow(new DataAccessResourceFailureException("password=secret"))
                .thenThrow(new IllegalStateException("password=secret"));

        McpTools.Result database = tools.call("get_booking", Map.of("bookingId", BOOKING_ID));
        McpTools.Result unexpected = tools.call("get_booking", Map.of("bookingId", BOOKING_ID));

        assertEquals("DATABASE_UNAVAILABLE", problem(database).get("code"));
        assertEquals(true, problem(database).get("retryable"));
        assertEquals("INTERNAL_ERROR", problem(unexpected).get("code"));
        assertFalse((database.json() + unexpected.json()).contains("secret"));
    }

    /** 경계의 값은 그 필드의 오류가 아니고, 넘긴 값은 그 필드의 오류여야 한다. */
    private int assertLimit(String tool, String field, Object allowed, Object refused) {
        Map<String, Object> accepted = problem(tools.call(tool, Map.of(field, allowed)));
        assertFalse(accepted.get("errors") instanceof Map<?, ?> errors && errors.containsKey(field), tool + "." + field);
        assertTrue(errors(tools.call(tool, Map.of(field, refused))).containsKey(field), tool + "." + field);
        return 1;
    }

    private Map<String, Object> errors(McpTools.Result result) {
        Map<String, Object> problem = problem(result);
        assertEquals("VALIDATION_FAILED", problem.get("code"), result.json());
        return child(problem, "errors");
    }

    private Map<String, Object> problem(McpTools.Result result) {
        assertTrue(result.failed(), result.json());
        return json.readValue(result.json(), Map.class);
    }

    private static void signIn(Set<ApiScope> scopes) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new ApiKeyPrincipal("key-1", "tenant-1", ApiKeyKind.SERVER, scopes, new ApiKeyLimits.Limits(1200, 200)),
                null, List.of()));
    }

    private static Set<String> names(List<Map<String, Object>> tools) {
        return tools.stream().map(tool -> (String) tool.get("name")).collect(Collectors.toCollection(TreeSet::new));
    }

    private static Map<String, Object> child(Map<String, Object> node, String name) {
        return (Map<String, Object>) node.get(name);
    }

    private List<Map<String, Object>> documented() {
        try {
            Map<String, Object> document = json.readValue(
                    Files.readString(Path.of("docs/api/v1/mcp-tools.json")), Map.class);
            return (List<Map<String, Object>>) document.get("tools");
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }
}
