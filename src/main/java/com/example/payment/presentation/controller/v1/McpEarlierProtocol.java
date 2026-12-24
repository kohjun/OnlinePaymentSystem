package com.example.payment.presentation.controller.v1;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import jakarta.servlet.http.HttpServlet;

import java.util.List;

/** {@code initialize}로 시작하는 MCP 2025-11-25와 그 이전 규격. 새 규격을 쓰지 않는 에이전트 앱을 위해 둔다. */
final class McpEarlierProtocol {

    private McpEarlierProtocol() {
    }

    static HttpServlet serve(McpTools tools) {
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .messageEndpoint(McpController.PATH)
                .maxRequestSize(McpController.MAX_REQUEST_BYTES)
                // 키를 브라우저에 두지 않으므로 Origin이 있는 요청은 받지 않는다. 새 규격 서버는 이것이 기본값이다.
                .httpHeaderValidator(DefaultServerTransportSecurityValidator.builder().build())
                .build();
        McpServer.sync(transport)
                .serverInfo(McpController.SERVER_NAME, McpController.SERVER_VERSION)
                .instructions(McpController.INSTRUCTIONS)
                .capabilities(ServerCapabilities.builder().tools(false).build())
                .jsonSchemaValidator(McpController.CHECKED_BY_TOOLS)
                // 다른 스레드로 넘기면 인증과 고객사 정보를 잃는다.
                .immediateExecution(true)
                .tools(specifications(tools))
                .build();
        return transport;
    }

    private static List<SyncToolSpecification> specifications(McpTools tools) {
        return tools.definitions().stream()
                .map(definition -> McpJsonDefaults.getMapper().convertValue(definition, Tool.class))
                .map(definition -> new SyncToolSpecification(definition, (context, request) ->
                        result(tools.call(request.name(), request.arguments()))))
                .toList();
    }

    private static CallToolResult result(McpTools.Result result) {
        return CallToolResult.builder().addTextContent(result.json()).isError(result.failed()).build();
    }
}
