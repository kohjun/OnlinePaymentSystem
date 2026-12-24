package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import com.example.payment.application.service.booking.BookingCaller;
import com.example.payment.application.service.booking.BookingCancellationService;
import com.example.payment.application.service.booking.BookingCatalogService;
import com.example.payment.application.service.booking.BookingService;
import com.example.payment.application.service.booking.BookingView;
import com.example.payment.domain.model.api.ApiScope;
import com.example.payment.infrastructure.security.SecurityAuditService;
import com.example.payment.infrastructure.security.apikey.ApiKeyCallLimiter;
import com.example.payment.infrastructure.security.apikey.ApiKeyPrincipal;
import com.example.payment.presentation.error.ApiProblems;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * MCP 도구 여섯 개. REST와 같은 서비스, 입력 검사, 응답 구조를 쓴다. MCP에만 있는 업무 규칙은 둘이다. create_booking을
 * 되풀이하면 진행 중인 예약을 돌려주고, request_cancellation은 어떤 키로도 승인을 기다린다.
 */
@Component
class McpTools {

    private static final int PAGE_SIZE = 20;

    private final BookingCatalogService catalog;
    private final BookingService bookings;
    private final BookingCancellationService cancellations;
    private final ApiKeyCallLimiter calls;
    private final SecurityAuditService audit;
    private final StrictJsonReader reader;
    private final JsonMapper jsonMapper;
    private final List<Map<String, Object>> definitions;
    private final Map<String, Tool> tools;

    McpTools(BookingCatalogService catalog, BookingService bookings, BookingCancellationService cancellations,
             ApiKeyCallLimiter calls, SecurityAuditService audit, StrictJsonReader reader, JsonMapper jsonMapper)
            throws IOException {
        this.catalog = catalog;
        this.bookings = bookings;
        this.cancellations = cancellations;
        this.calls = calls;
        this.audit = audit;
        this.reader = reader;
        this.jsonMapper = jsonMapper;
        this.definitions = readDefinitions(jsonMapper);
        this.tools = Map.of(
                "search_slots", tool(ApiScope.SLOTS_READ, SearchSlots.class, this::searchSlots),
                "create_booking", tool(ApiScope.BOOKINGS_WRITE, CreateBooking.class, this::createBooking),
                "create_checkout_link", tool(ApiScope.BOOKINGS_WRITE, BookingId.class, this::createCheckoutLink),
                "get_booking", tool(ApiScope.BOOKINGS_READ, BookingId.class, this::getBooking),
                "release_booking", tool(ApiScope.BOOKINGS_WRITE, BookingId.class, this::releaseBooking),
                "request_cancellation",
                tool(ApiScope.CANCELLATIONS_REQUEST, RequestCancellation.class, this::requestCancellation));
    }

    /** @param arguments 도구의 인자. 선언한 필드 이름은 도구의 inputSchema와 같다 */
    record Tool(ApiScope scope, Class<? extends Record> arguments,
                BiFunction<ApiKeyPrincipal, Map<String, Object>, Object> action) {
    }

    /** @param json 성공하면 REST와 같은 구조, 실패하면 REST와 같은 Problem */
    record Result(String json, boolean failed) {
    }

    record SearchSlots(String slotId, String query, String offeringId, String from, String to, Integer partySize,
                       String cursor) {
    }

    record CreateBooking(String slotId, Integer quantity, List<String> unitIds, String customerReference,
                         Long expectedTotalAmount, Integer holdMinutes) {
    }

    record BookingId(String bookingId) {
    }

    record RequestCancellation(String bookingId, Long expectedRefundAmount, String reason) {
    }

    /** 클라이언트에 알릴 도구의 이름, 설명, 입력 형식. */
    List<Map<String, Object>> definitions() {
        return definitions;
    }

    Map<String, Tool> tools() {
        return tools;
    }

    /**
     * 요청을 인증한 스레드에서 부른다. 실패도 예외가 아니라 결과로 돌려준다. 에이전트가 사유를 읽고 고쳐서 다시 부를 수
     * 있어야 한다.
     */
    Result call(String name, Map<String, Object> arguments) {
        ApiKeyPrincipal key = (ApiKeyPrincipal) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        try {
            calls.count(key);
            Tool tool = tools.get(name);
            requireScope(key, name, tool.scope());
            return new Result(jsonMapper.writeValueAsString(
                    tool.action().apply(key, arguments != null ? arguments : Map.of())), false);
        } catch (RuntimeException failure) {
            ApiProblemException problem = ApiV1ExceptionHandler.asProblem(failure);
            return new Result(jsonMapper.writeValueAsString(
                    ApiProblems.of(problem.code(), problem.getMessage(), problem.properties())), true);
        }
    }

    /** slotId를 주면 그 시간만 찾는다. 지정 좌석을 등록할 수 있게 되면 좌석도 함께 돌려준다. */
    private SlotPageResponse searchSlots(ApiKeyPrincipal key, SearchSlots input) {
        FieldErrors errors = new FieldErrors();
        if (input.slotId() != null) {
            errors.externalId("slotId", input.slotId());
            errors.throwIfAny();
            return new SlotPageResponse(List.of(SlotResponse.of(catalog.slot(key.tenantId(), input.slotId()))), null);
        }
        errors.nonBlankText("query", input.query(), SlotSearch.MAX_QUERY_LENGTH);
        errors.range("partySize", input.partySize(), 1, SlotSearch.MAX_PARTY_SIZE);
        return SlotPageResponse.of(catalog.bookableSlots(key.tenantId(),
                SlotSearch.query(errors, input.offeringId(), input.query(), input.from(), input.to(),
                        input.partySize() != null ? input.partySize() : 1, input.cursor(), PAGE_SIZE)));
    }

    private BookingResponse createBooking(ApiKeyPrincipal key, CreateBooking input) {
        FieldErrors errors = new FieldErrors();
        errors.customerReference("customerReference",
                errors.required("customerReference", input.customerReference()));
        errors.range("expectedTotalAmount", errors.required("expectedTotalAmount", input.expectedTotalAmount()),
                0, Long.MAX_VALUE);
        return respond(key, bookings.createOrResume(caller(key),
                CreateBookingInput.request(errors, input.slotId(), input.quantity(), input.unitIds(),
                        input.customerReference(), input.expectedTotalAmount(), input.holdMinutes())));
    }

    private BookingResponse createCheckoutLink(ApiKeyPrincipal key, BookingId input) {
        return respond(key, bookings.createCheckout(caller(key), valid(input.bookingId())));
    }

    private BookingResponse getBooking(ApiKeyPrincipal key, BookingId input) {
        return respond(key, bookings.get(caller(key), valid(input.bookingId())));
    }

    private BookingResponse releaseBooking(ApiKeyPrincipal key, BookingId input) {
        return respond(key, bookings.release(caller(key), valid(input.bookingId())));
    }

    private BookingResponse requestCancellation(ApiKeyPrincipal key, RequestCancellation input) {
        FieldErrors errors = new FieldErrors();
        errors.bookingId("bookingId", errors.required("bookingId", input.bookingId()));
        errors.range("expectedRefundAmount", errors.required("expectedRefundAmount", input.expectedRefundAmount()),
                0, Long.MAX_VALUE);
        errors.nonBlankText("reason", input.reason(), CancellationInput.MAX_REASON_LENGTH);
        errors.throwIfAny();
        return respond(key, cancellations.request(caller(key), input.bookingId(),
                input.expectedRefundAmount(), input.reason()));
    }

    /** MCP는 에이전트가 쓰는 통로다. 승인할 수 있는 키를 연결해도 취소는 요청까지만 하고 돈을 움직이지 않는다. */
    private static BookingCaller caller(ApiKeyPrincipal key) {
        return BookingController.caller(key).withoutApproval();
    }

    private String valid(String bookingId) {
        FieldErrors errors = new FieldErrors();
        errors.bookingId("bookingId", errors.required("bookingId", bookingId));
        errors.throwIfAny();
        return bookingId;
    }

    private BookingResponse respond(ApiKeyPrincipal key, BookingView booking) {
        return BookingResponse.of(booking, BookingController.showsContact(key));
    }

    private void requireScope(ApiKeyPrincipal key, String name, ApiScope scope) {
        if (!key.allows(scope)) {
            audit.recordDenied("API_SCOPE", "API", "/mcp " + name, "Missing scope: " + scope.value());
            throw new ApiProblemException(ApiErrorCode.ACCESS_DENIED,
                    "이 키에는 필요한 권한이 없습니다: " + scope.value(), Map.of("requiredScope", scope.value()));
        }
    }

    private <T extends Record> Tool tool(ApiScope scope, Class<T> type,
                                         BiFunction<ApiKeyPrincipal, T, Object> action) {
        return new Tool(scope, type, (key, arguments) -> action.apply(key, reader.read(arguments, type)));
    }

    /** 문서의 {@code _meta}는 REST 작업과 권한을 연결한 설계 정보라 클라이언트에 보내지 않는다. */
    private static List<Map<String, Object>> readDefinitions(JsonMapper jsonMapper) throws IOException {
        try (InputStream file = new ClassPathResource("mcp/mcp-tools.json").getInputStream()) {
            Map<String, List<Map<String, Object>>> document = jsonMapper.readValue(file, new TypeReference<>() {
            });
            List<Map<String, Object>> tools = document.get("tools");
            tools.forEach(tool -> tool.remove("_meta"));
            return tools;
        }
    }
}
