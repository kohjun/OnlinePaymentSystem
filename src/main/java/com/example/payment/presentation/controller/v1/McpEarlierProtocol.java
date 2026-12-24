package com.example.payment.presentation.controller.v1;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ErrorCodes;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import jakarta.servlet.http.HttpServlet;
import reactor.core.publisher.Mono;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.util.List;

/** {@code initialize}로 시작하는 MCP 2025-11-25와 그 이전 규격. 새 규격을 쓰지 않는 에이전트 앱을 위해 둔다. */
final class McpEarlierProtocol {

    private McpEarlierProtocol() {
    }

    static HttpServlet serve(McpTools tools) {
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .messageEndpoint(McpController.PATH)
                .jsonMapper(new JacksonMcpJsonMapper(JsonMapper.builder().addModule(
                        new SimpleModule().addSerializer(McpError.class, new TransportErrorSerializer())).build()))
                .maxRequestSize(McpController.MAX_REQUEST_BYTES)
                // 키를 브라우저에 두지 않으므로 Origin이 있는 요청은 받지 않는다. 새 규격 서버는 이것이 기본값이다.
                .httpHeaderValidator(DefaultServerTransportSecurityValidator.builder().build())
                .build();
        McpServer.sync(new CheckedTransport(transport))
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

    /**
     * SDK는 params가 규격과 다르면 예외의 내용을 그대로 답한다. 새 규격처럼 어느 요청이 틀렸는지만 알린다. 도구는 실패를 결과로
     * 돌려주므로 여기까지 오는 내부 오류는 params를 읽지 못한 것뿐이다.
     */
    private record CheckedTransport(HttpServletStatelessServerTransport servlet) implements McpStatelessServerTransport {

        @Override
        public void setMcpHandler(McpStatelessServerHandler server) {
            servlet.setMcpHandler(new McpStatelessServerHandler() {
                @Override
                public Mono<JSONRPCResponse> handleRequest(McpTransportContext context, JSONRPCRequest request) {
                    JSONRPCResponse malformed = JSONRPCResponse.error(request.id(),
                            new JSONRPCError(ErrorCodes.INVALID_PARAMS, "Malformed params for " + request.method()));
                    return Mono.defer(() -> server.handleRequest(context, request))
                            .map(response -> response.error() != null
                                    && response.error().code() == ErrorCodes.INTERNAL_ERROR ? malformed : response)
                            .onErrorReturn(malformed);
                }

                @Override
                public Mono<Void> handleNotification(McpTransportContext context, JSONRPCNotification notification) {
                    return server.handleNotification(context, notification);
                }
            });
        }

        @Override
        public Mono<Void> closeGracefully() {
            return servlet.closeGracefully();
        }
    }

    /** SDK는 요청을 읽기 전에 난 오류를 예외 객체째로 내보내 호출 스택까지 보인다. JSON-RPC 오류만 남긴다. */
    private static final class TransportErrorSerializer extends ValueSerializer<McpError> {

        @Override
        public void serialize(McpError failure, JsonGenerator json, SerializationContext context) {
            JSONRPCError error = failure.getJsonRpcError();
            json.writeStartObject();
            json.writeStringProperty("jsonrpc", McpSchema.JSONRPC_VERSION);
            json.writeNullProperty("id");
            json.writePOJOProperty("error", error.code() == ErrorCodes.INTERNAL_ERROR
                    ? new JSONRPCError(ErrorCodes.INTERNAL_ERROR, "Internal error") : error);
            json.writeEndObject();
        }
    }
}
