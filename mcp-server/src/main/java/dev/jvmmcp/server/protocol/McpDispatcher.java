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

/**
 * Handles JSON-RPC 2.0 protocol dispatching for the MCP server.
 *
 * <p>Supports both the legacy {@code 2024-11-05} protocol revision and the {@code 2026-07-28}
 * revision (including {@code server/discover}). Both {@code tools/list} and {@code tools/call}
 * intentionally permit stateless invocations without requiring a prior {@code initialize} or {@code
 * notifications/initialized} handshake, supporting both MCP {@code 2026-07-28} stateless clients
 * and legacy stdio clients that issue tool requests directly after {@code initialize}.
 */
public class McpDispatcher {

    public static final String PROTOCOL_VERSION = "2024-11-05";
    public static final String LATEST_PROTOCOL_VERSION = "2026-07-28";
    public static final List<String> SUPPORTED_PROTOCOL_VERSIONS =
            List.of(LATEST_PROTOCOL_VERSION, PROTOCOL_VERSION);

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
    private final AtomicReference<String> negotiatedProtocolVersion =
            new AtomicReference<>(PROTOCOL_VERSION);
    private final ThreadLocal<RequestObserver> requestObserver = new ThreadLocal<>();

    /** Observes the individual requests dispatched from a transport frame. */
    public interface RequestObserver {
        boolean before(Map<String, Object> request);

        void after(Map<String, Object> request, Optional<Map<String, Object>> response);
    }

    public McpDispatcher(ToolRegistry toolRegistry) {
        this(toolRegistry, "jvm-mcp", JvmMcp.getVersion());
    }

    public McpDispatcher(ToolRegistry toolRegistry, String serverName, String serverVersion) {
        this.toolRegistry = toolRegistry;
        this.serverName = serverName;
        this.serverVersion = serverVersion;
    }

    /** Returns whether a client has completed {@code notifications/initialized}. */
    public boolean isInitialized() {
        return lifecycleState.get() == LifecycleState.INITIALIZED;
    }

    /**
     * Returns the MCP protocol version negotiated during {@code initialize}, or {@link
     * #PROTOCOL_VERSION} when running statelessly before initialization.
     */
    public String getNegotiatedProtocolVersion() {
        return negotiatedProtocolVersion.get();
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

    /** Dispatches a frame while observing each request, including requests inside a batch. */
    public Optional<Object> dispatch(String requestLine, RequestObserver observer) {
        RequestObserver previous = requestObserver.get();
        requestObserver.set(observer);
        try {
            return dispatch(requestLine);
        } finally {
            if (previous == null) {
                requestObserver.remove();
            } else {
                requestObserver.set(previous);
            }
        }
    }

    /** Returns the target of a well-formed cancellation notification, if present. */
    public static Optional<Object> cancellationRequestId(Map<?, ?> request) {
        if (!"2.0".equals(request.get("jsonrpc"))
                || request.containsKey("id")
                || !"notifications/cancelled".equals(request.get("method"))
                || !(request.get("params") instanceof Map<?, ?> params)
                || (params.containsKey("reason") && !(params.get("reason") instanceof String))) {
            return Optional.empty();
        }
        Object id = params.get("requestId");
        return id instanceof String || id instanceof Number ? Optional.of(id) : Optional.empty();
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

        RequestObserver observer = requestObserver.get();
        if (observer != null && !observer.before(req)) {
            return Optional.empty();
        }
        Optional<Map<String, Object>> response = Optional.empty();
        try {
            response = handleRequestUnobserved(req);
            return response;
        } finally {
            if (observer != null) {
                observer.after(req, response);
            }
        }
    }

    private Optional<Map<String, Object>> handleRequestUnobserved(Map<String, Object> req) {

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
        if ("notifications/cancelled".equals(method) && !req.containsKey("id")) {
            return cancellationRequestId(req).isPresent()
                    ? Map.of()
                    : invalidParamsError("Invalid cancellation params");
        }
        if ("initialize".equals(method)) {
            Map<String, Object> params = requireObjectParams(req);
            if (params == null) {
                return invalidParamsError("Invalid params: 'params' must be an object");
            }
            Object rawVersion = params.get("protocolVersion");
            if (params.containsKey("protocolVersion") && rawVersion != null) {
                if (!(rawVersion instanceof String pv) || pv.isBlank()) {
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
            String negotiatedVersion =
                    rawVersion instanceof String pv && SUPPORTED_PROTOCOL_VERSIONS.contains(pv)
                            ? pv
                            : PROTOCOL_VERSION;
            negotiatedProtocolVersion.set(negotiatedVersion);
            lifecycleState.set(LifecycleState.INITIALIZING);
            return Map.of(
                    "protocolVersion", negotiatedVersion,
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

        if ("server/discover".equals(method)) {
            Map<String, Object> params = requireObjectParams(req);
            if (params == null) {
                return invalidParamsError("Invalid params: 'params' must be an object");
            }
            return Map.of(
                    "resultType",
                    "complete",
                    "supportedVersions",
                    SUPPORTED_PROTOCOL_VERSIONS,
                    "capabilities",
                    Map.of("tools", Map.of()),
                    "_meta",
                    Map.of(
                            "io.modelcontextprotocol/serverInfo",
                            Map.of("name", serverName, "version", serverVersion)),
                    "instructions",
                    "JVM diagnostic MCP server exposing local JVM, Spring Boot, HikariCP, Actuator, and PostgreSQL inspection tools.");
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
            // tools/list is not paginated and never issues a nextCursor, so any cursor a
            // client sends is unknown. The MCP pagination spec requires -32602 for those.
            if (params.get("cursor") != null) {
                return invalidParamsError("Invalid params: unknown pagination cursor");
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
