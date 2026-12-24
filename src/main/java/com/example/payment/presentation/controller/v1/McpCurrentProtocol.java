package com.example.payment.presentation.controller.v1;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import jakarta.servlet.http.HttpServlet;

import java.time.Duration;
import java.util.List;

/** MCP 2026-07-28 규격. */
final class McpCurrentProtocol {

    /** 도구 목록은 배포할 때만 바뀌고 어느 키에나 같다. */
    private static final long CACHE_MS = Duration.ofHours(1).toMillis();

    private McpCurrentProtocol() {
    }

    static HttpServlet serve(McpTools tools) {
        return HttpServletMcpTransport.builder(McpServer.builder()
                        .serverInfo(Implementation.builder(McpController.SERVER_NAME, McpController.SERVER_VERSION).build())
                        .instructions(McpController.INSTRUCTIONS)
                        .discoverCache(CACHE_MS, CacheScope.PUBLIC)
                        .feature(ToolsFeature.ofSync(repository(tools), McpJsonDefaults.getMapper(),
                                McpController.CHECKED_BY_TOOLS, CACHE_MS, CacheScope.PUBLIC))
                        .build())
                .endpoint(McpController.PATH)
                .maxRequestSize(McpController.MAX_REQUEST_BYTES)
                .build();
    }

    private static McpSyncToolRepository repository(McpTools tools) {
        List<McpSyncTool> all = tools.definitions().stream()
                .map(definition -> McpJsonDefaults.getMapper().convertValue(definition, Tool.class))
                .map(definition -> McpSyncTool.of(definition, (context, request) ->
                        McpSyncResponse.result(result(tools.call(request.name(), request.arguments())))))
                .toList();
        return new McpSyncToolRepository() {
            @Override
            public ToolsPage list(McpRequestContext context, String cursor) {
                return ToolsPage.of(all.stream().map(McpSyncTool::definition).toList());
            }

            @Override
            public McpSyncTool find(McpRequestContext context, String name) {
                return all.stream().filter(tool -> tool.definition().name().equals(name)).findFirst().orElse(null);
            }
        };
    }

    private static CallToolResult result(McpTools.Result result) {
        return CallToolResult.builder().addContent(TextContent.builder(result.json()).build())
                .isError(result.failed()).build();
    }
}
