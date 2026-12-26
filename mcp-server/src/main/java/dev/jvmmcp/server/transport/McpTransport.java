package dev.jvmmcp.server.transport;

import dev.jvmmcp.core.util.SimpleJson;
import dev.jvmmcp.server.protocol.McpDispatcher;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Manages stdio transport, line reading loop, virtual-thread concurrency, synchronized response
 * writing, and graceful termination.
 */
public class McpTransport {

    private final McpDispatcher dispatcher;
    private final ExecutorService customExecutor;
    private final Duration shutdownTimeout;
    private final ReentrantLock responseLock = new ReentrantLock();

    private static final class OutputExecutorHolder {
        private static final ExecutorService EXECUTOR =
                Executors.newCachedThreadPool(
                        Thread.ofPlatform().daemon().name("mcp-stdio-output-", 0).factory());
    }

    public McpTransport(McpDispatcher dispatcher) {
        this(dispatcher, null);
    }

    public McpTransport(McpDispatcher dispatcher, ExecutorService customExecutor) {
        this.dispatcher = dispatcher;
        this.customExecutor = customExecutor;
        this.shutdownTimeout = dispatcher.getRequestTimeout().plusSeconds(5);
    }

    public int start(InputStream in) {
        return start(in, System.out);
    }

    public int start(InputStream in, OutputStream out) {
        PrintStream printStream;
        if (out instanceof PrintStream ps && StandardCharsets.UTF_8.equals(ps.charset())) {
            printStream = ps;
        } else {
            printStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        }
        return start(in, printStream);
    }

    public static final int MAX_REQUEST_BYTES = 4 * 1024 * 1024; // 4MB

    public int start(InputStream in, PrintStream out) {
        ExecutorService executor =
                customExecutor != null
                        ? customExecutor
                        : Executors.newVirtualThreadPerTaskExecutor();
        SessionRequests session = new SessionRequests();
        try {
            try (BoundedLineReader reader = new BoundedLineReader(in, MAX_REQUEST_BYTES)) {
                while (true) {
                    String line;
                    try {
                        line = reader.readLine();
                    } catch (CharacterCodingException e) {
                        System.err.println(
                                "[jvm-mcp] Request rejected: invalid UTF-8 byte sequence");
                        sendResponse(
                                out, dispatcher.formatParseError("Invalid UTF-8 byte sequence"));
                        continue;
                    } catch (LineTooLargeException e) {
                        System.err.println("[jvm-mcp] Request rejected: " + e.getMessage());
                        sendResponse(
                                out,
                                dispatcher.formatParseError(
                                        "Request exceeds maximum size limit of "
                                                + MAX_REQUEST_BYTES
                                                + " bytes"));
                        continue;
                    }

                    if (line == null) {
                        break;
                    }
                    if (isJsonBlank(line)) {
                        continue;
                    }
                    final String requestLine = line;
                    FrameRequests requests = session.prepare(requestLine);
                    executor.submit(
                            () -> {
                                Object response = null;
                                try {
                                    response =
                                            dispatcher.dispatch(requestLine, requests).orElse(null);
                                } catch (Throwable t) {
                                    System.err.println(
                                            "[jvm-mcp] Error processing request ("
                                                    + t.getClass().getSimpleName()
                                                    + "): "
                                                    + t.getMessage());
                                    response = recoverFailure(requestLine);
                                } finally {
                                    requests.finish(out, response);
                                }
                            });
                }
            }
        } catch (Exception e) {
            System.err.println("[jvm-mcp] Fatal server error: " + e.getMessage());
            return 1;
        } finally {
            if (customExecutor == null) {
                executor.shutdown();
                try {
                    if (!executor.awaitTermination(
                            shutdownTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                        executor.shutdownNow();
                    }
                } catch (InterruptedException ie) {
                    executor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }

        return 0;
    }

    private static Object requestId(Map<?, ?> request) {
        Object id = request.get("id");
        if (!request.containsKey("id")
                || !(id instanceof String || id instanceof Number)
                || !"2.0".equals(request.get("jsonrpc"))
                || !(request.get("method") instanceof String method)
                || method.isBlank()) {
            return null;
        }
        return normalizeId(id);
    }

    private static Object normalizeId(Object id) {
        return id instanceof Number number
                ? new BigDecimal(number.toString()).stripTrailingZeros()
                : id;
    }

    private static final class InFlightRequest {
        private final Object id;
        private boolean cancelled;
        private Thread runner;

        private InFlightRequest(Object id) {
            this.id = id;
        }
    }

    private final class SessionRequests {
        private final Object lock = new Object();
        private final Map<Object, List<InFlightRequest>> active = new HashMap<>();

        private FrameRequests prepare(String line) {
            FrameRequests frame = new FrameRequests(this);
            Object parsed;
            try {
                parsed = SimpleJson.parse(line);
            } catch (IllegalArgumentException e) {
                return frame;
            }
            if (parsed instanceof List<?> batch) {
                for (Object item : batch) {
                    prepareItem(frame, item);
                }
            } else {
                prepareItem(frame, parsed);
            }
            return frame;
        }

        private void prepareItem(FrameRequests frame, Object item) {
            if (!(item instanceof Map<?, ?> request)) {
                return;
            }
            Optional<Object> cancelledId = McpDispatcher.cancellationRequestId(request);
            synchronized (lock) {
                if (cancelledId.isPresent()) {
                    List<InFlightRequest> matches = active.remove(normalizeId(cancelledId.get()));
                    if (matches != null) {
                        for (InFlightRequest match : matches) {
                            match.cancelled = true;
                            if (match.runner != null) {
                                match.runner.interrupt();
                            }
                        }
                    }
                    return;
                }
                Object id = requestId(request);
                if (id != null) {
                    InFlightRequest inFlight = new InFlightRequest(id);
                    active.computeIfAbsent(id, ignored -> new ArrayList<>()).add(inFlight);
                    frame.add(inFlight);
                }
            }
        }

        private void remove(InFlightRequest request) {
            List<InFlightRequest> matches = active.get(request.id);
            if (matches != null) {
                matches.remove(request);
                if (matches.isEmpty()) {
                    active.remove(request.id);
                }
            }
        }
    }

    private final class FrameRequests implements McpDispatcher.RequestObserver {
        private final SessionRequests session;
        private final List<InFlightRequest> requests = new ArrayList<>();
        private final Map<Object, ArrayDeque<InFlightRequest>> byId = new HashMap<>();
        private final Map<Object, InFlightRequest> responses = new IdentityHashMap<>();
        private InFlightRequest current;

        private FrameRequests(SessionRequests session) {
            this.session = session;
        }

        private void add(InFlightRequest request) {
            requests.add(request);
            byId.computeIfAbsent(request.id, ignored -> new ArrayDeque<>()).add(request);
        }

        @Override
        public boolean before(Map<String, Object> request) {
            Object id = requestId(request);
            synchronized (session.lock) {
                ArrayDeque<InFlightRequest> matching = id != null ? byId.get(id) : null;
                current = matching != null ? matching.poll() : null;
                if (current == null) {
                    return true;
                }
                if (current.cancelled) {
                    current = null;
                    return false;
                }
                current.runner = Thread.currentThread();
                return true;
            }
        }

        @Override
        public void after(Map<String, Object> request, Optional<Map<String, Object>> response) {
            boolean cancelled = false;
            synchronized (session.lock) {
                if (current != null) {
                    current.runner = null;
                    InFlightRequest completed = current;
                    response.ifPresent(value -> responses.put(value, completed));
                    cancelled = current.cancelled;
                    current = null;
                }
            }
            if (cancelled) {
                // A cancelled batch item must not interrupt the next item on this worker.
                Thread.interrupted();
            }
        }

        private void finish(PrintStream out, Object response) {
            // Reserve output order before deciding which responses are still cancellable.
            responseLock.lock();
            try {
                Object filtered = response;
                synchronized (session.lock) {
                    if (response instanceof List<?> batch) {
                        List<Object> remaining = new ArrayList<>();
                        for (Object item : batch) {
                            InFlightRequest request = responses.get(item);
                            if (request == null || !request.cancelled) {
                                remaining.add(item);
                            }
                        }
                        filtered = remaining.isEmpty() ? null : remaining;
                    } else if (response != null) {
                        InFlightRequest request = responses.get(response);
                        if (request == null && requests.size() == 1) {
                            request = requests.getFirst();
                        }
                        if (request != null && request.cancelled) {
                            filtered = null;
                        }
                    }
                    for (InFlightRequest request : requests) {
                        session.remove(request);
                    }
                }
                sendResponse(out, filtered);
            } finally {
                responseLock.unlock();
            }
        }
    }

    public void sendResponse(PrintStream out, Object response) {
        if (response == null) {
            return;
        }
        String frame;
        try {
            frame = SimpleJson.toJson(response);
        } catch (Throwable t) {
            System.err.println("[jvm-mcp] Failed to serialize response");
            Object id = response instanceof Map<?, ?> map ? validId(map.get("id")) : null;
            frame = SimpleJson.toJson(internalError(id));
        }
        responseLock.lock();
        try {
            if (!Thread.currentThread().isVirtual()) {
                writeFrame(out, frame);
                return;
            }
            // PrintStream uses intrinsic locks, so run blocking writes on a platform thread.
            String outputFrame = frame;
            try {
                CompletableFuture.runAsync(
                                () -> writeFrame(out, outputFrame), OutputExecutorHolder.EXECUTOR)
                        .join();
            } catch (RuntimeException e) {
                System.err.println("[jvm-mcp] Failed to write response");
            }
        } finally {
            responseLock.unlock();
        }
    }

    private void writeFrame(PrintStream out, String frame) {
        try {
            out.println(frame);
            out.flush();
            if (out.checkError()) {
                System.err.println("[jvm-mcp] Failed to write response");
            }
        } catch (Throwable t) {
            System.err.println("[jvm-mcp] Failed to write response");
        }
    }

    private Object recoverFailure(String line) {
        Object parsed;
        try {
            parsed = SimpleJson.parse(line);
        } catch (IllegalArgumentException e) {
            return dispatcher.formatParseError("Malformed JSON");
        }
        if (parsed instanceof List<?> batch) {
            if (batch.isEmpty()) {
                return dispatcher.formatInvalidRequest(
                        null, "Invalid Request: batch array cannot be empty");
            }
            boolean expectsResponse =
                    batch.stream()
                            .anyMatch(
                                    item ->
                                            !(item instanceof Map<?, ?> m)
                                                    || m.containsKey("id")
                                                    || !"2.0".equals(m.get("jsonrpc"))
                                                    || !(m.get("method") instanceof String method)
                                                    || method.isBlank());
            return expectsResponse ? internalError(null) : null;
        }
        if (!(parsed instanceof Map<?, ?> request)) {
            return dispatcher.formatInvalidRequest(null, "Invalid Request");
        }
        Object id = request.get("id");
        if (id != null && !(id instanceof String) && !(id instanceof Number)) {
            return dispatcher.formatInvalidRequest(null, "Invalid Request");
        }
        if (!"2.0".equals(request.get("jsonrpc"))
                || !(request.get("method") instanceof String method)
                || method.isBlank()) {
            return dispatcher.formatInvalidRequest(id, "Invalid Request");
        }
        return request.containsKey("id") ? internalError(id) : null;
    }

    private static boolean isJsonBlank(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return false;
            }
        }
        return true;
    }

    private static Object validId(Object id) {
        return id instanceof String || id instanceof Number ? id : null;
    }

    private static Map<String, Object> internalError(Object id) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", Map.of("code", -32603, "message", "Internal error"));
        return response;
    }
}
