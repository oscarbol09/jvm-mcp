package dev.jvmmcp.server.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import dev.jvmmcp.server.tool.ToolHandler;
import dev.jvmmcp.server.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class McpDispatcherTest {

    private ToolRegistry registry;
    private McpDispatcher dispatcher;

    @Test
    void cancellationNotificationRequiresAValidTargetAndEnvelope() {
        Map<String, Object> valid =
                Map.of(
                        "jsonrpc", "2.0",
                        "method", "notifications/cancelled",
                        "params", Map.of("requestId", 3, "reason", "no longer needed"));
        assertThat(McpDispatcher.cancellationRequestId(valid)).contains(3);
        assertThat(
                        McpDispatcher.cancellationRequestId(
                                Map.of(
                                        "jsonrpc",
                                        "2.0",
                                        "method",
                                        "notifications/cancelled",
                                        "params",
                                        Map.of("requestId", "3"))))
                .contains("3");
        assertThat(
                        McpDispatcher.cancellationRequestId(
                                Map.of(
                                        "jsonrpc",
                                        "2.0",
                                        "id",
                                        9,
                                        "method",
                                        "notifications/cancelled",
                                        "params",
                                        Map.of("requestId", 3))))
                .isEmpty();
        assertThat(
                        McpDispatcher.cancellationRequestId(
                                Map.of(
                                        "jsonrpc",
                                        "1.0",
                                        "method",
                                        "notifications/cancelled",
                                        "params",
                                        Map.of("requestId", 3))))
                .isEmpty();
        assertThat(
                        McpDispatcher.cancellationRequestId(
                                Map.of(
                                        "jsonrpc",
                                        "2.0",
                                        "method",
                                        "notifications/cancelled",
                                        "params",
                                        Map.of("requestId", true))))
                .isEmpty();
        assertThat(
                        McpDispatcher.cancellationRequestId(
                                Map.of(
                                        "jsonrpc",
                                        "2.0",
                                        "method",
                                        "notifications/cancelled",
                                        "params",
                                        Map.of("requestId", 3, "reason", 1))))
                .isEmpty();
        assertThat(dispatcher.handleRequest(valid)).isEmpty();
    }

    @Test
    void requestObserverHandlesBatchItemsAndIsScopedToDispatch() {
        List<Object> observedIds = new ArrayList<>();
        McpDispatcher.RequestObserver observer =
                new McpDispatcher.RequestObserver() {
                    @Override
                    public boolean before(Map<String, Object> request) {
                        observedIds.add(request.get("id"));
                        return !Integer.valueOf(1).equals(request.get("id"));
                    }

                    @Override
                    public void after(
                            Map<String, Object> request, Optional<Map<String, Object>> response) {
                        assertThat(response).isPresent();
                    }
                };
        Object result =
                dispatcher
                        .dispatch(
                                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}]",
                                observer)
                        .orElseThrow();
        assertThat(observedIds).containsExactly(1, 2);
        assertThat(result)
                .isEqualTo(List.of(Map.of("jsonrpc", "2.0", "id", 2, "result", Map.of())));
        assertThat(dispatcher.dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .isPresent();
    }

    @BeforeEach
    void setUp() {
        registry = new ToolRegistry();
        registry.register(
                new ToolHandler() {
                    @Override
                    public List<String> toolNames() {
                        return List.of("mock_tool");
                    }

                    @Override
                    public List<Map<String, Object>> toolDefinitions() {
                        return List.of(
                                Map.of(
                                        "name",
                                        "mock_tool",
                                        "description",
                                        "Mock tool description"));
                    }

                    @Override
                    public Map<String, Object> execute(
                            String toolName, Map<String, Object> arguments) {
                        return Map.of(
                                "content", List.of(Map.of("type", "text", "text", "mock_result")));
                    }
                });
        dispatcher = new McpDispatcher(registry, "test-mcp", "2.0.0");
    }

    @SuppressWarnings("unchecked")
    private Optional<Map<String, Object>> dispatchMap(String line) {
        return dispatcher.dispatch(line).map(value -> (Map<String, Object>) value);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dispatchRequiredMap(String line) {
        return (Map<String, Object>) dispatcher.dispatch(line).orElseThrow();
    }

    @Test
    @DisplayName("dispatch handles initialize method properly")
    void testInitialize() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("jsonrpc")).isEqualTo("2.0");
        assertThat(resp.get("id")).isEqualTo(1);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        assertThat(result.get("protocolVersion")).isEqualTo("2024-11-05");
        assertThat(dispatcher.getNegotiatedProtocolVersion()).isEqualTo("2024-11-05");
        assertThat(dispatcher.isInitialized()).isFalse();

        @SuppressWarnings("unchecked")
        Map<String, Object> serverInfo = (Map<String, Object>) result.get("serverInfo");
        assertThat(serverInfo.get("name")).isEqualTo("test-mcp");
        assertThat(serverInfo.get("version")).isEqualTo("2.0.0");
    }

    @Test
    @DisplayName("initialize negotiates 2026-07-28 when requested by client")
    @SuppressWarnings("unchecked")
    void testInitializeNegotiatesLatestProtocolVersion() {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2026-07-28\","
                        + "\"capabilities\":{},\"clientInfo\":{\"name\":\"client\",\"version\":\"1.0\"}}}";
        Map<String, Object> resp = dispatchRequiredMap(line);
        Map<String, Object> result = (Map<String, Object>) resp.get("result");

        assertThat(result).containsEntry("protocolVersion", "2026-07-28");
        assertThat(dispatcher.getNegotiatedProtocolVersion()).isEqualTo("2026-07-28");
        assertThat(dispatcher.isInitialized()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"2024-11-05\"", "\"2025-03-26\"", "null"})
    @DisplayName("initialize echoes 2024-11-05 for legacy, unsupported, or null protocolVersion")
    @SuppressWarnings("unchecked")
    void testInitializeFallsBackToLegacyProtocolVersion(String requestedVersionJson) {
        String line =
                String.format(
                        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\",\"params\":{\"protocolVersion\":%s}}",
                        requestedVersionJson);
        Map<String, Object> resp = dispatchRequiredMap(line);
        Map<String, Object> result = (Map<String, Object>) resp.get("result");

        assertThat(result).containsEntry("protocolVersion", "2024-11-05");
        assertThat(dispatcher.getNegotiatedProtocolVersion()).isEqualTo("2024-11-05");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null"})
    @DisplayName("server/discover returns stateless MCP 2026-07-28 discovery metadata")
    @SuppressWarnings("unchecked")
    void testServerDiscoverValidParams(String paramsJson) {
        String line =
                String.format(
                        "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"server/discover\",\"params\":%s}",
                        paramsJson);
        Map<String, Object> resp = dispatchRequiredMap(line);
        assertThat(resp).containsEntry("id", 4).doesNotContainKey("error");

        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        assertThat(result)
                .containsEntry("resultType", "complete")
                .containsEntry("supportedVersions", List.of("2026-07-28", "2024-11-05"))
                .containsEntry("capabilities", Map.of("tools", Map.of()))
                .containsEntry(
                        "instructions",
                        "JVM diagnostic MCP server exposing local JVM, Spring Boot, HikariCP, Actuator, and PostgreSQL inspection tools.");

        Map<String, Object> meta = (Map<String, Object>) result.get("_meta");
        assertThat(meta)
                .containsEntry(
                        "io.modelcontextprotocol/serverInfo",
                        Map.of("name", "test-mcp", "version", "2.0.0"));
        assertThat(dispatcher.isInitialized()).isFalse();
    }

    @Test
    @DisplayName("server/discover succeeds when params is omitted")
    @SuppressWarnings("unchecked")
    void testServerDiscoverWithoutParams() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"server/discover\"}";
        Map<String, Object> resp = dispatchRequiredMap(line);
        Map<String, Object> result = (Map<String, Object>) resp.get("result");

        assertThat(result).containsEntry("resultType", "complete");
        assertThat((Map<String, Object>) result.get("_meta"))
                .containsKey("io.modelcontextprotocol/serverInfo");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"invalid\"", "[1,2]", "42", "true"})
    @DisplayName("server/discover rejects non-object params with -32602")
    @SuppressWarnings("unchecked")
    void testServerDiscoverInvalidParams(String invalidParamsJson) {
        String line =
                String.format(
                        "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"server/discover\",\"params\":%s}",
                        invalidParamsJson);
        Map<String, Object> resp = dispatchRequiredMap(line);

        assertThat(resp).containsKey("error").doesNotContainKey("result");
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32602);
        assertThat(error.get("message").toString()).contains("Invalid params");
    }

    @Test
    @DisplayName("stateless tools/list and tools/call succeed before notifications/initialized")
    @SuppressWarnings("unchecked")
    void testStatelessToolCallsAllowedWithoutInitializedNotification() {
        String initLine =
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\"}}";
        dispatchRequiredMap(initLine);
        assertThat(dispatcher.isInitialized()).isFalse();

        Map<String, Object> listResp =
                dispatchRequiredMap("{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/list\"}");
        Map<String, Object> listResult = (Map<String, Object>) listResp.get("result");
        assertThat((List<?>) listResult.get("tools")).hasSize(1);

        Map<String, Object> callResp =
                dispatchRequiredMap(
                        "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"mock_tool\",\"arguments\":{}}}");
        assertThat(callResp).containsKey("result").doesNotContainKey("error");
        assertThat(dispatcher.isInitialized()).isFalse();
    }

    @Test
    @DisplayName("dispatch handles ping method properly")
    void testPing() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"ping\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo("abc");
        assertThat(resp.get("result")).isEqualTo(Map.of());
    }

    @Test
    @DisplayName("dispatch handles tools/list properly")
    void testToolsList() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":100,\"method\":\"tools/list\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(100);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) result.get("tools");
        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).get("name")).isEqualTo("mock_tool");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"unknown\"", "\"\"", "\"   \""})
    @DisplayName("tools/list rejects any non-null cursor with -32602 because it never issues one")
    @SuppressWarnings("unchecked")
    void testToolsListRejectsUnknownCursor(String cursorJson) {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"tools/list\",\"params\":{\"cursor\":"
                        + cursorJson
                        + "}}";
        Map<String, Object> resp = dispatchRequiredMap(line);

        assertThat(resp).containsKey("error").doesNotContainKey("result");
        assertThat(resp.get("id")).isEqualTo(101);
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32602);
        assertThat((String) error.get("message")).contains("unknown pagination cursor");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                ",\"params\":{}",
                ",\"params\":{\"cursor\":null}",
            })
    @DisplayName("tools/list without a cursor (no params, {} or cursor: null) returns the tools")
    @SuppressWarnings("unchecked")
    void testToolsListWithoutCursorReturnsTools(String paramsJson) {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":102,\"method\":\"tools/list\"" + paramsJson + "}";
        Map<String, Object> resp = dispatchRequiredMap(line);

        assertThat(resp).containsKey("result").doesNotContainKey("error");
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        assertThat((List<Map<String, Object>>) result.get("tools")).hasSize(1);
        assertThat(result).doesNotContainKey("nextCursor");
    }

    @Test
    @DisplayName("dispatch handles tools/call properly")
    void testToolsCallSuccess() {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":200,\"method\":\"tools/call\",\"params\":{\"name\":\"mock_tool\",\"arguments\":{}}}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(200);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("mock_result");
    }

    @Test
    @DisplayName("dispatch returns -32602 when tools/call has null or missing params")
    void testToolsCallInvalidParams() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":201,\"method\":\"tools/call\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(201);

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32602);
        assertThat(error.get("message")).isEqualTo("Invalid params");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"invalid string\"", "[\"item1\", \"item2\"]", "123", "true"})
    @DisplayName("dispatch returns -32602 when tools/call has non-object arguments")
    void testToolsCallNonObjectArguments(String invalidArgsJson) {
        String line =
                String.format(
                        "{\"jsonrpc\":\"2.0\",\"id\":202,\"method\":\"tools/call\",\"params\":{\"name\":\"mock_tool\",\"arguments\":%s}}",
                        invalidArgsJson);
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(202);

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32602);
        assertThat(error.get("message").toString()).contains("Invalid params");
    }

    @Test
    @DisplayName("dispatch handles tools/call without arguments properly")
    void testToolsCallWithoutArguments() {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":203,\"method\":\"tools/call\",\"params\":{\"name\":\"mock_tool\"}}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(203);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("mock_result");
    }

    @Test
    @DisplayName("dispatch handles tools/call with explicit null arguments properly")
    void testToolsCallWithNullArguments() {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":204,\"method\":\"tools/call\",\"params\":{\"name\":\"mock_tool\",\"arguments\":null}}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(204);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("mock_result");
    }

    @Test
    @DisplayName("dispatch returns -32601 Method not found for unknown methods")
    void testMethodNotFound() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":300,\"method\":\"custom/action\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(300);

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32601);
        assertThat(error.get("message")).isEqualTo("Method not found");
    }

    @Test
    @DisplayName("dispatch ignores notifications without id")
    void testNotifications() {
        String line = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/test\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("malformedInputs")
    @DisplayName("dispatch returns -32700 for empty input and malformed JSON")
    void testParseError(String line) {
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32700);
        assertThat(error.get("message").toString()).contains("Parse error:");
    }

    private static Stream<Arguments> malformedInputs() {
        return Stream.of(
                Arguments.of((String) null),
                Arguments.of(""),
                Arguments.of(" \t\n"),
                Arguments.of("{not a json}"),
                Arguments.of("{\"jsonrpc\":"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "42", "\"x\"", "true", "null"})
    @DisplayName(
            "dispatch returns -32600 for valid JSON values that are not request objects or non-empty batches")
    void testNonObjectJsonRequest(String line) {
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("jsonrpc")).isEqualTo("2.0");
        assertThat(resp.get("id")).isNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32600);
        assertThat(error.get("message").toString()).contains("Invalid Request");
    }

    @Test
    @DisplayName("handleRequest returns empty on null request")
    void testNullRequest() {
        assertThat(dispatcher.handleRequest(null)).isEmpty();
    }

    @Test
    @DisplayName("error formatting methods produce compliant JSON-RPC 2.0 payloads")
    void testErrorFormatters() {
        Map<String, Object> parseErr = dispatcher.formatParseError("syntax issue");
        assertThat(parseErr.get("id")).isNull();
        assertThat(((Map<?, ?>) parseErr.get("error")).get("code")).isEqualTo(-32700);

        Map<String, Object> notFound = dispatcher.formatMethodNotFound(42);
        assertThat(notFound.get("id")).isEqualTo(42);
        assertThat(((Map<?, ?>) notFound.get("error")).get("code")).isEqualTo(-32601);

        Map<String, Object> invalidParams = dispatcher.formatInvalidParams(43, "bad parameter");
        assertThat(invalidParams.get("id")).isEqualTo(43);
        assertThat(((Map<?, ?>) invalidParams.get("error")).get("code")).isEqualTo(-32602);
        assertThat(((Map<?, ?>) invalidParams.get("error")).get("message"))
                .isEqualTo("bad parameter");

        Map<String, Object> defaultInvalidParams = dispatcher.formatInvalidParams(44, null);
        assertThat(((Map<?, ?>) defaultInvalidParams.get("error")).get("message"))
                .isEqualTo("Invalid params");

        Map<String, Object> internalErr = dispatcher.formatInternalError(45, "database down");
        assertThat(internalErr.get("id")).isEqualTo(45);
        assertThat(((Map<?, ?>) internalErr.get("error")).get("code")).isEqualTo(-32603);
    }

    @Test
    @DisplayName("dispatch returns -32600 when jsonrpc version is missing or invalid")
    void testInvalidJsonRpcVersion() {
        String line = "{\"id\":1,\"method\":\"ping\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32600);
        assertThat(error.get("message").toString()).contains("Invalid Request");
    }

    @Test
    @DisplayName("dispatch returns -32600 when method is missing or not a string")
    void testMissingMethod() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":1}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32600);
    }

    @Test
    @DisplayName("dispatch returns -32600 when id type is not a string, number or null")
    void testInvalidIdType() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":[1, 2],\"method\":\"ping\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32600);
        assertThat(error.get("message").toString())
                .contains("Invalid Request: 'id' must be a String, Number, or null");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"jsonrpc\":\"1.0\",\"id\":[1,2],\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":123}",
                "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"\"}"
            })
    @DisplayName("invalid id types are never echoed even when other request fields are invalid")
    void testInvalidIdTakesPrecedence(String line) {
        Map<String, Object> response = dispatchRequiredMap(line);

        assertThat(response.get("id")).isNull();
        assertThat(response).containsKey("error").doesNotContainKey("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertThat(error.get("code")).isEqualTo(-32600);
        assertThat(error.get("message").toString()).contains("'id'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   "})
    @DisplayName("tools/call rejects empty or whitespace-only tool names")
    void testBlankToolName(String toolName) {
        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":205,\"method\":\"tools/call\",\"params\":{\"name\":\""
                        + toolName
                        + "\"}}";
        Map<String, Object> response = dispatchRequiredMap(line);

        assertThat(response.get("id")).isEqualTo(205);
        assertThat(response).containsKey("error").doesNotContainKey("result");
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.get("error");
        assertThat(error.get("code")).isEqualTo(-32602);
        assertThat(error.get("message")).isEqualTo("Invalid params");
    }

    @Test
    @DisplayName("dispatch supports requests with explicit id: null")
    void testExplicitNullId() {
        String line = "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}";
        Optional<Map<String, Object>> response = dispatchMap(line);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        assertThat(resp.get("id")).isNull();
        assertThat(resp.get("result")).isEqualTo(Map.of());
    }

    @Test
    @DisplayName(
            "dispatch sanitizes internal errors and does not expose raw exception text to client")
    void testInternalErrorSanitization() {
        ToolRegistry throwingRegistry =
                new ToolRegistry() {
                    @Override
                    public Map<String, Object> execute(
                            String toolName, Map<String, Object> arguments) {
                        throw new RuntimeException(
                                "Sensitive PostgreSQL db password: secret123 at /etc/passwd");
                    }
                };
        McpDispatcher throwingDispatcher = new McpDispatcher(throwingRegistry);

        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":500,\"method\":\"tools/call\",\"params\":{\"name\":\"faulty_tool\",\"arguments\":{}}}";
        @SuppressWarnings("unchecked")
        Optional<Map<String, Object>> response =
                throwingDispatcher.dispatch(line).map(value -> (Map<String, Object>) value);

        assertThat(response).isPresent();
        Map<String, Object> resp = response.get();
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32603);
        String msg = (String) error.get("message");
        assertThat(msg).doesNotContain("secret123");
        assertThat(msg).doesNotContain("/etc/passwd");
        assertThat(msg).contains("Internal error");
    }

    @Test
    @DisplayName(
            "dispatch handles mixed JSON-RPC 2.0 batch requests and skips notification outputs")
    @SuppressWarnings("unchecked")
    void testBatchMixedRequestsAndInvalidElements() {
        String batch =
                "[1,"
                        + "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
                        + "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/list\"}]";
        Object dispatched = dispatcher.dispatch(batch).orElseThrow();
        assertThat(dispatched).isInstanceOf(List.class);
        List<Map<String, Object>> responses = (List<Map<String, Object>>) dispatched;
        assertThat(responses).hasSize(3);
        assertThat(((Map<String, Object>) responses.get(0).get("error")).get("code"))
                .isEqualTo(-32600);
        assertThat(responses.get(1)).containsEntry("id", 1).containsEntry("result", Map.of());
        assertThat(responses.get(2)).containsEntry("id", "t").containsKey("result");
        assertThat(dispatcher.isInitialized()).isTrue();
    }

    @Test
    @DisplayName("dispatch returns empty when a batch contains only notifications")
    void testBatchNotificationsOnlyReturnsEmpty() {
        String batch =
                "[{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/custom\"}]";
        assertThat(dispatcher.dispatch(batch)).isEmpty();
        assertThat(dispatcher.isInitialized()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"initialize\",\"params\":\"invalid\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"initialize\",\"params\":[1,2]}",
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"initialize\",\"params\":{\"protocolVersion\":123}}",
                "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\" \"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":18,\"method\":\"initialize\",\"params\":{\"capabilities\":\"invalid\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":19,\"method\":\"initialize\",\"params\":{\"clientInfo\":[]}}",
                "{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"notifications/initialized\",\"params\":\"invalid\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"ping\",\"params\":\"invalid\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"tools/list\",\"params\":42}",
                "{\"jsonrpc\":\"2.0\",\"id\":16,\"method\":\"tools/list\",\"params\":{\"cursor\":99}}"
            })
    @DisplayName("lifecycle methods reject non-object or malformed params with -32602")
    @SuppressWarnings("unchecked")
    void testLifecycleMethodsValidateParams(String line) {
        Map<String, Object> resp = dispatchRequiredMap(line);
        assertThat(resp).containsKey("error").doesNotContainKey("result");
        assertThat(((Map<String, Object>) resp.get("error")).get("code")).isEqualTo(-32602);
    }

    @Test
    @DisplayName("unknown method with primitive params returns -32601 Method not found")
    @SuppressWarnings("unchecked")
    void testUnknownMethodWithPrimitiveParamsReturnsMethodNotFound() {
        String req =
                "{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"unknown/action\",\"params\":\"bad\"}";
        Map<String, Object> resp = dispatchRequiredMap(req);
        assertThat(resp).containsKey("error").doesNotContainKey("result");
        assertThat(((Map<String, Object>) resp.get("error")).get("code")).isEqualTo(-32601);
    }

    @Test
    @DisplayName("dispatch converts LinkageError or other Throwables into -32603 responses")
    void testInternalErrorCatchingThrowable() {
        ToolRegistry errorRegistry =
                new ToolRegistry() {
                    @Override
                    public Map<String, Object> execute(
                            String toolName, Map<String, Object> arguments) {
                        throw new LinkageError("jdk.attach native symbol missing");
                    }
                };
        McpDispatcher errorDispatcher = new McpDispatcher(errorRegistry);

        String line =
                "{\"jsonrpc\":\"2.0\",\"id\":501,\"method\":\"tools/call\",\"params\":{\"name\":\"faulty_tool\",\"arguments\":{}}}";
        Optional<Object> response = errorDispatcher.dispatch(line);

        assertThat(response).isPresent();
        @SuppressWarnings("unchecked")
        Map<String, Object> resp = (Map<String, Object>) response.get();
        assertThat(resp.get("id")).isEqualTo(501);
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) resp.get("error");
        assertThat(error.get("code")).isEqualTo(-32603);
        assertThat(error.get("message").toString())
                .contains("Internal error")
                .doesNotContain("native symbol");
    }
}
