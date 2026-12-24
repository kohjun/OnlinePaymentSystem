package com.example.payment.presentation.controller.v1;

import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse;
import io.modelcontextprotocol.modern.McpHttp;
import io.modelcontextprotocol.spec.ProtocolVersions;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import java.io.IOException;
import java.util.Set;

/**
 * MCP 주소. 2026-07-28 규격과 {@code initialize}로 시작하는 이전 규격을 함께 받는다. 새 규격은 모든 요청에 버전 헤더를
 * 붙이므로, 헤더가 없거나 이전 버전이면 이전 규격이다. 어느 쪽이든 세션을 두지 않는다.
 */
@Controller
class McpController {

    static final String PATH = "/mcp";
    static final String SERVER_NAME = "everysale-bookings";
    static final String SERVER_VERSION = "1.0.0";
    static final String INSTRUCTIONS = """
            Books time slots sold by one merchant. The usual order is search_slots, create_booking, \
            create_checkout_link, then get_booking while the payment is pending. Only status CONFIRMED means booked; \
            for any other status follow nextAction. All amounts are in KRW. \
            A failed call returns a problem object: decide by its code, and repeat the same call only when \
            retryable is true, after retryAfterSeconds if present.""";
    /** 도구의 인자는 길어야 몇 KB다. */
    static final int MAX_REQUEST_BYTES = 64 * 1024;

    /** 입력은 {@link McpTools}가 REST와 같은 규칙으로 검사하고 Problem으로 답한다. */
    static final JsonSchemaValidator CHECKED_BY_TOOLS = (schema, content) -> ValidationResponse.asValid(null);

    private static final Set<String> EARLIER_VERSIONS = Set.of(ProtocolVersions.MCP_2025_03_26,
            ProtocolVersions.MCP_2025_06_18, ProtocolVersions.MCP_2025_11_25);

    private final HttpServlet current;
    private final HttpServlet earlier;

    McpController(McpTools tools) {
        this.current = McpCurrentProtocol.serve(tools);
        this.earlier = McpEarlierProtocol.serve(tools);
    }

    /** 도구는 이 스레드에서 실행된다. 인증과 고객사 정보가 스레드에 묶여 있다. */
    @RequestMapping(PATH)
    void handle(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        String version = request.getHeader(McpHttp.Headers.MCP_PROTOCOL_VERSION);
        (version == null || EARLIER_VERSIONS.contains(version) ? earlier : current).service(request, response);
    }
}
