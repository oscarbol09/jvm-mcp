package dev.jvmmcp.server.protocol;

import dev.jvmmcp.JvmMcp;
import dev.jvmmcp.core.util.SimpleJson;
import dev.jvmmcp.server.tool.ToolArgs;
import dev.jvmmcp.server.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** Handles JSON-RPC 2.0 protocol dispatching for MCP server. */
public class McpDispatcher {

    public static final String PROTOCOL_VERSION = "2024-11-05";

    private enum LifecycleState {
        UNINITIALIZED,
        INITIALIZING,
        INITIALIZED
    }

    private final ToolRegistry toolRegistry;
    private final String serverName;
    private final String serverVersion;
    private final AtomicReference<LifecycleState> lifecycleState =
            new AtomicReference<>(LifecycleState.UNINITIALIZED);

    public McpDispatcher(ToolRegistry toolRegistry) {
        this(toolRegistry, "jvm-mcp", JvmMcp.getVersion());
    }

    public McpDispatcher(ToolRegistry toolRegistry, String serverName, String serverVersion) {
        this.toolRegistry = toolRegistry;
        this.serverName = serverName;
        this.serverVersion = serverVersion;
    }

    public boolean isInitialized() {
        return lifecycleState.get() == LifecycleState.INITIALIZED;
    }

    /**
     * Parses a raw line of input and dispatches it as a JSON-RPC request or batch.
     *
     * @param requestLine raw JSON string
     * @return response object (single map or batch list) if a response is expected, or empty for
     *     notifications
     */
    public Optional<Object> dispatch(String requestLine) {
        Object parsed;
        try {
            if (requestLine == null || requestLine.isBlank()) {
                throw new IllegalArgumentException("Expected JSON Object but found: null");
            }
            parsed = SimpleJson.parse(requestLine);
        } catch (IllegalArgumentException e) {
            System.err.println("[jvm-mcp] Error processing request: " + e.getMessage());
            return Optional.of(formatParseError(e.getMessage()));
        }

        if (parsed instanceof Map<?, ?> requestMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> req = (Map<String, Object>) requestMap;
            return handleRequest(req).map(resp -> (Object) resp);
        }

        if (parsed instanceof List<?> batch) {
            return handleBatch(batch);
        }

        return Optional.of(
                formatInvalidRequest(
                        null, "Invalid Request: top-level JSON value must be an object or array"));
    }

    private Optional<Object> handleBatch(List<?> batch) {
        if (batch.isEmpty()) {
            return Optional.of(
                    formatInvalidRequest(null, "Invalid Request: batch array cannot be empty"));
        }
        List<Map<String, Object>> responses = new ArrayList<>();
        for (Object item : batch) {
            if (item instanceof Map<?, ?> itemMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> req = (Map<String, Object>) itemMap;
                handleRequest(req).ifPresent(responses::add);
            } else {
                responses.add(
                        formatInvalidRequest(
                                null, "Invalid Request: batch element must be an object"));
            }
        }
        return responses.isEmpty() ? Optional.empty() : Optional.of(responses);
    }

    /**
     * Dispatches an already-parsed JSON-RPC request map.
     *
     * @param req request map
     * @return response map if a response is expected, or empty for notifications
     */
    public Optional<Map<String, Object>> handleRequest(Map<String, Object> req) {
        if (req == null) {
            return Optional.empty();
        }

        // 1. Validate id type first to avoid echoing an invalid id in error responses.
        if (req.containsKey("id")) {
            Object id = req.get("id");
            if (id != null && !(id instanceof String) && !(id instanceof Number)) {
                return Optional.of(
                        formatInvalidRequest(
                                null, "Invalid Request: 'id' must be a String, Number, or null"));
            }
        }

        // 2. Validate JSON-RPC version
        Object jsonrpc = req.get("jsonrpc");
        if (!"2.0".equals(jsonrpc)) {
            return Optional.of(
                    formatInvalidRequest(
                            req.get("id"), "Invalid Request: 'jsonrpc' must be exactly '2.0'"));
        }

        // 3. Validate method
        Object methodObj = req.get("method");
        if (!(methodObj instanceof String method) || method.isBlank()) {
            return Optional.of(
                    formatInvalidRequest(
                            req.get("id"), "Invalid Request: 'method' must be a non-empty string"));
        }

        // 4. Distinguish notifications from requests
        boolean isNotification = !req.containsKey("id");
        if (isNotification) {
            try {
                processMethod(method, req);
            } catch (Throwable t) {
                System.err.println("[jvm-mcp] Error processing notification: " + t.getMessage());
            }
            return Optional.empty();
        }

        Object id = req.get("id");
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);

        try {
            Map<String, Object> result = processMethod(method, req);
            if (result != null && result.containsKey("error")) {
                response.put("error", result.get("error"));
            } else {
                response.put("result", result != null ? result : Map.of());
            }
            return Optional.of(response);
        } catch (Throwable t) {
            String errorRef = java.util.UUID.randomUUID().toString().substring(0, 8);
            System.err.println(
                    "[jvm-mcp] [err-"
                            + errorRef
                            + "] Internal error handling request ("
                            + t.getClass().getSimpleName()
                            + "): "
                            + t.getMessage());
            response.put(
                    "error",
                    Map.of("code", -32603, "message", "Internal error (ref: " + errorRef + ")"));
            return Optional.of(response);
        }
    }

    private Map<String, Object> processMethod(String method, Map<String, Object> req) {
        if ("initialize".equals(method)) {
            Map<String, Object> params = requireObjectParams(req);
            if (params == null) {
                return invalidParamsError("Invalid params: 'params' must be an object");
            }
            if (params.containsKey("protocolVersion") && params.get("protocolVersion") != null) {
                if (!(params.get("protocolVersion") instanceof String pv) || pv.isBlank()) {
                    return invalidParamsError(
                            "Invalid params: 'protocolVersion' must be a non-empty string");
                }
            }
            if (params.containsKey("capabilities")
                    && params.get("capabilities") != null
                    && !(params.get("capabilities") instanceof Map<?, ?>)) {
                return invalidParamsError("Invalid params: 'capabilities' must be an object");
            }
            if (params.containsKey("clientInfo")
                    && params.get("clientInfo") != null
                    && !(params.get("clientInfo") instanceof Map<?, ?>)) {
                return invalidParamsError("Invalid params: 'clientInfo' must be an object");
            }
            lifecycleState.set(LifecycleState.INITIALIZING);
            return Map.of(
                    "protocolVersion", PROTOCOL_VERSION,
                    "capabilities", Map.of("tools", Map.of()),
                    "serverInfo", Map.of("name", serverName, "version", serverVersion));
        }

        if ("notifications/initialized".equals(method)) {
            Map<String, Object> params = requireObjectParams(req);
            if (params == null) {
                return invalidParamsError("Invalid params: 'params' must be an object");
            }
            lifecycleState.set(LifecycleState.INITIALIZED);
            return Map.of();
        }

        if ("ping".equals(method)) {
            Map<String, Object> params = requireObjectParams(req);
            if (params == null) {
                return invalidParamsError("Invalid params: 'params' must be an object");
            }
            return Map.of();
        }

        if ("tools/list".equals(method)) {
            Map<String, Object> params = requireObjectParams(req);
            if (params == null) {
                return invalidParamsError("Invalid params: 'params' must be an object");
            }
            if (params.containsKey("cursor")
                    && params.get("cursor") != null
                    && !(params.get("cursor") instanceof String)) {
                return invalidParamsError("Invalid params: 'cursor' must be a string");
            }
            return Map.of("tools", toolRegistry.getToolsList());
        }

        if ("tools/call".equals(method)) {
            Map<String, Object> params = ToolArgs.asMap(req.get("params"));
            if (params != null
                    && params.get("name") instanceof String toolName
                    && !toolName.isBlank()) {
                Object rawArgs = params.get("arguments");
                if (rawArgs != null && !(rawArgs instanceof Map<?, ?>)) {
                    return invalidParamsError("Invalid params: 'arguments' must be an object");
                }
                Map<String, Object> args = ToolArgs.asMap(rawArgs);
                return toolRegistry.execute(toolName, args != null ? args : Map.of());
            } else {
                return invalidParamsError("Invalid params");
            }
        }

        return Map.of("error", Map.of("code", -32601, "message", "Method not found"));
    }

    private static Map<String, Object> requireObjectParams(Map<String, Object> req) {
        if (!req.containsKey("params") || req.get("params") == null) {
            return Map.of();
        }
        return ToolArgs.asMap(req.get("params"));
    }

    private static Map<String, Object> invalidParamsError(String message) {
        return Map.of("error", Map.of("code", -32602, "message", message));
    }

    public Map<String, Object> formatParseError(String message) {
        Map<String, Object> errResp = new LinkedHashMap<>();
        errResp.put("jsonrpc", "2.0");
        errResp.put("id", null);
        errResp.put("error", Map.of("code", -32700, "message", "Parse error: " + message));
        return errResp;
    }

    /** Maximum time allowed for a tool request before its timeout response is produced. */
    public java.time.Duration getRequestTimeout() {
        return toolRegistry.getToolTimeout();
    }

    public Map<String, Object> formatInvalidRequest(Object id, String message) {
        Map<String, Object> errResp = new LinkedHashMap<>();
        errResp.put("jsonrpc", "2.0");
        errResp.put("id", id);
        errResp.put(
                "error",
                Map.of("code", -32600, "message", message != null ? message : "Invalid Request"));
        return errResp;
    }

    public Map<String, Object> formatMethodNotFound(Object id) {
        Map<String, Object> errResp = new LinkedHashMap<>();
        errResp.put("jsonrpc", "2.0");
        errResp.put("id", id);
        errResp.put("error", Map.of("code", -32601, "message", "Method not found"));
        return errResp;
    }

    public Map<String, Object> formatInvalidParams(Object id, String message) {
        Map<String, Object> errResp = new LinkedHashMap<>();
        errResp.put("jsonrpc", "2.0");
        errResp.put("id", id);
        errResp.put(
                "error",
                Map.of("code", -32602, "message", message != null ? message : "Invalid params"));
        return errResp;
    }

    public Map<String, Object> formatInternalError(Object id, String message) {
        Map<String, Object> errResp = new LinkedHashMap<>();
        errResp.put("jsonrpc", "2.0");
        errResp.put("id", id);
        errResp.put(
                "error",
                Map.of("code", -32603, "message", message != null ? message : "Internal error"));
        return errResp;
    }
}
