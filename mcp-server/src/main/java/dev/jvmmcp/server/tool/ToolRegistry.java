package dev.jvmmcp.server.tool;

import dev.jvmmcp.core.util.SensitiveDataRedactor;
import java.lang.System.Logger;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manages registration and lookup of ToolHandlers and delegates execution. Enforces per-tool
 * execution timeouts and automatic redaction of operational secrets.
 */
public class ToolRegistry implements AutoCloseable {

    private static final Logger LOGGER = System.getLogger(ToolRegistry.class.getName());
    private static final String ATTACH_GUIDANCE =
            "Run jvm-mcp on a full JDK with the jdk.attach module available.";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
    private static final int DEFAULT_MAX_CONCURRENT_EXECUTIONS = 8;
    private static final Duration DEFAULT_ABANDONED_PERMIT_GRACE = Duration.ofSeconds(15);

    private final List<ToolHandler> registeredHandlers = new ArrayList<>();
    private final Map<String, ToolHandler> handlerMap = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> definitionMap = new LinkedHashMap<>();
    private final Duration toolTimeout;
    private final int maxConcurrentExecutions;
    private final Duration abandonedPermitGrace;
    private final Semaphore executionSlots;
    private final ExecutorService executorService;
    private final ExecutorService abandonmentWatcherExecutor;

    public ToolRegistry() {
        this(DEFAULT_TIMEOUT);
    }

    public ToolRegistry(Duration toolTimeout) {
        this(toolTimeout, DEFAULT_MAX_CONCURRENT_EXECUTIONS);
    }

    ToolRegistry(Duration toolTimeout, int maxConcurrentExecutions) {
        this(toolTimeout, maxConcurrentExecutions, DEFAULT_ABANDONED_PERMIT_GRACE);
    }

    ToolRegistry(Duration toolTimeout, int maxConcurrentExecutions, Duration abandonedPermitGrace) {
        if (maxConcurrentExecutions <= 0) {
            throw new IllegalArgumentException("maxConcurrentExecutions must be positive");
        }
        if (abandonedPermitGrace != null
                && (abandonedPermitGrace.isNegative() || abandonedPermitGrace.isZero())) {
            throw new IllegalArgumentException("abandonedPermitGrace must be positive");
        }
        this.toolTimeout = toolTimeout != null ? toolTimeout : DEFAULT_TIMEOUT;
        this.maxConcurrentExecutions = maxConcurrentExecutions;
        this.abandonedPermitGrace =
                abandonedPermitGrace != null
                        ? abandonedPermitGrace
                        : DEFAULT_ABANDONED_PERMIT_GRACE;
        this.executionSlots = new Semaphore(maxConcurrentExecutions);
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
        this.abandonmentWatcherExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Configured execution timeout, also used to bound transport shutdown. */
    public Duration getToolTimeout() {
        return toolTimeout;
    }

    public void register(ToolHandler handler) {
        if (handler == null) {
            return;
        }
        List<String> names = new ArrayList<>(handler.toolNames());
        Set<String> uniqueNames = new HashSet<>();
        // Validate the whole handler before changing either registration index.
        for (String name : names) {
            if (handlerMap.containsKey(name) || !uniqueNames.add(name)) {
                throw new IllegalArgumentException("Duplicate tool registration for: " + name);
            }
        }
        registeredHandlers.add(handler);
        for (String name : names) {
            handlerMap.put(name, handler);
        }
        for (Map<String, Object> definition : handler.toolDefinitions()) {
            Object nameObj = definition.get("name");
            if (nameObj instanceof String defName) {
                definitionMap.putIfAbsent(defName, definition);
            }
        }
    }

    public Optional<ToolHandler> getHandler(String toolName) {
        if (toolName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(handlerMap.get(toolName));
    }

    public List<Map<String, Object>> getToolsList() {
        Map<String, Map<String, Object>> tools = new LinkedHashMap<>();
        for (ToolHandler handler : registeredHandlers) {
            for (Map<String, Object> definition : handler.toolDefinitions()) {
                tools.putIfAbsent((String) definition.get("name"), definition);
            }
        }
        return new ArrayList<>(tools.values());
    }

    public Map<String, Object> execute(String toolName, Map<String, Object> arguments) {
        ToolHandler handler = toolName != null ? handlerMap.get(toolName) : null;
        if (handler == null) {
            return Map.of(
                    "content",
                    List.of(Map.of("type", "text", "text", "Unknown tool: " + toolName)),
                    "isError",
                    true);
        }

        Optional<String> unknownArgsError = validateClosedSchemaArguments(toolName, arguments);
        if (unknownArgsError.isPresent()) {
            return errorResult(unknownArgsError.get());
        }

        if (!executionSlots.tryAcquire()) {
            return Map.of(
                    "content",
                    List.of(
                            Map.of(
                                    "type",
                                    "text",
                                    "text",
                                    "Tool execution rejected: concurrency limit reached (max "
                                            + maxConcurrentExecutions
                                            + ")")),
                    "isError",
                    true);
        }

        AtomicBoolean permitReleased = new AtomicBoolean(false);
        Runnable releasePermit =
                () -> {
                    if (permitReleased.compareAndSet(false, true)) {
                        executionSlots.release();
                    }
                };
        AtomicReference<WorkerState> workerState = new AtomicReference<>(WorkerState.PENDING);
        CountDownLatch workerDone = new CountDownLatch(1);

        Future<Map<String, Object>> future;
        try {
            future =
                    executorService.submit(
                            () -> {
                                if (!workerState.compareAndSet(
                                        WorkerState.PENDING, WorkerState.RUNNING)) {
                                    workerDone.countDown();
                                    return Map.of();
                                }
                                try {
                                    return handler.execute(toolName, arguments);
                                } finally {
                                    releasePermit.run();
                                    workerDone.countDown();
                                }
                            });
        } catch (RejectedExecutionException e) {
            workerState.compareAndSet(WorkerState.PENDING, WorkerState.CANCELLED);
            releasePermit.run();
            workerDone.countDown();
            return errorResult("Tool registry is closed");
        } catch (RuntimeException e) {
            releasePermit.run();
            workerDone.countDown();
            throw e;
        }

        try {
            Map<String, Object> rawResult =
                    future.get(toolTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return sanitizeResult(rawResult);
        } catch (InterruptedException e) {
            cancelWorker(future, workerState, releasePermit, permitReleased, workerDone, toolName);
            Thread.currentThread().interrupt();
            return Map.of(
                    "content",
                    List.of(
                            Map.of(
                                    "type",
                                    "text",
                                    "text",
                                    "Tool execution interrupted " + toolName)),
                    "isError",
                    true);

        } catch (TimeoutException e) {
            cancelWorker(future, workerState, releasePermit, permitReleased, workerDone, toolName);
            return Map.of(
                    "content",
                    List.of(
                            Map.of(
                                    "type",
                                    "text",
                                    "text",
                                    "Tool execution timed out after "
                                            + toolTimeout.toSeconds()
                                            + " seconds: "
                                            + toolName)),
                    "isError",
                    true);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return executionFailureResult(toolName, cause);
        } catch (Exception e) {
            cancelWorker(future, workerState, releasePermit, permitReleased, workerDone, toolName);
            return executionFailureResult(toolName, e);
        }
    }

    private Map<String, Object> executionFailureResult(String toolName, Throwable cause) {
        String message = cause.getMessage();
        boolean attachFailure =
                cause instanceof LinkageError
                        && message != null
                        && (message.contains("com/sun/tools/attach/")
                                || message.contains("com.sun.tools.attach."));
        String type = cause.getClass().getSimpleName();
        Logger.Level level =
                cause instanceof IllegalArgumentException
                        ? Logger.Level.DEBUG
                        : Logger.Level.WARNING;
        // Even redacted exception text can contain unlabelled credentials.
        LOGGER.log(
                level,
                "Tool execution failed for "
                        + toolName
                        + " ("
                        + (type.isBlank() ? "Throwable" : type)
                        + ")"
                        + (attachFailure ? ": " + ATTACH_GUIDANCE : ""));

        String detail = message;
        if (message == null || message.isBlank()) {
            detail = type.isBlank() ? cause.getClass().getName() : type;
        }
        String sanitized = SensitiveDataRedactor.redact(detail);
        if (attachFailure) {
            sanitized = "JVM Attach API unavailable: " + sanitized + ". " + ATTACH_GUIDANCE;
        }
        return errorResult("Error executing tool: " + sanitized);
    }

    private void cancelWorker(
            Future<?> future,
            AtomicReference<WorkerState> workerState,
            Runnable releasePermit,
            AtomicBoolean permitReleased,
            CountDownLatch workerDone,
            String toolName) {
        future.cancel(true);
        if (workerState.compareAndSet(WorkerState.PENDING, WorkerState.CANCELLED)) {
            releasePermit.run();
            return;
        }
        if (workerState.get() == WorkerState.RUNNING && !permitReleased.get()) {
            scheduleAbandonedPermitGraceWaiter(workerDone, releasePermit, permitReleased, toolName);
        }
    }

    private void scheduleAbandonedPermitGraceWaiter(
            CountDownLatch workerDone,
            Runnable releasePermit,
            AtomicBoolean permitReleased,
            String toolName) {
        try {
            abandonmentWatcherExecutor.submit(
                    () -> {
                        try {
                            boolean completed =
                                    workerDone.await(
                                            abandonedPermitGrace.toNanos(), TimeUnit.NANOSECONDS);
                            if (!completed && !permitReleased.get()) {
                                LOGGER.log(
                                        Logger.Level.WARNING,
                                        "Tool execution worker for {0} did not terminate within"
                                                + " {1}ms after cancellation; releasing abandoned"
                                                + " concurrency permit",
                                        toolName,
                                        abandonedPermitGrace.toMillis());
                                releasePermit.run();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
        } catch (RejectedExecutionException e) {
            LOGGER.log(
                    Logger.Level.DEBUG,
                    "Skipped abandonment grace watcher because ToolRegistry is shutting down",
                    e);
        }
    }

    private Optional<String> validateClosedSchemaArguments(
            String toolName, Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> definition = definitionMap.get(toolName);
        if (definition == null
                || !(definition.get("inputSchema") instanceof Map<?, ?> schema)
                || !Boolean.FALSE.equals(schema.get("additionalProperties"))) {
            return Optional.empty();
        }
        Map<?, ?> properties =
                schema.get("properties") instanceof Map<?, ?> declared ? declared : Map.of();
        List<String> unknownKeys = new ArrayList<>();
        for (Object rawKey : arguments.keySet()) {
            String key = rawKey != null ? rawKey.toString() : "null";
            if (!properties.containsKey(key)) {
                unknownKeys.add(SensitiveDataRedactor.redact(key));
            }
        }
        if (unknownKeys.isEmpty()) {
            return Optional.empty();
        }
        String allowed =
                properties.isEmpty()
                        ? " (this tool accepts no arguments)"
                        : ". Allowed arguments: "
                                + properties.keySet().stream()
                                        .map(Object::toString)
                                        .sorted()
                                        .reduce((a, b) -> a + ", " + b)
                                        .orElse("");
        return Optional.of(
                "Unknown argument(s) for tool '"
                        + toolName
                        + "': "
                        + String.join(", ", unknownKeys)
                        + allowed);
    }

    private Map<String, Object> errorResult(String message) {
        return Map.of("content", List.of(Map.of("type", "text", "text", message)), "isError", true);
    }

    private enum WorkerState {
        PENDING,
        RUNNING,
        CANCELLED
    }

    @Override
    public void close() {
        abandonmentWatcherExecutor.shutdownNow();
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(2, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sanitizeResult(Map<String, Object> result) {
        if (result == null) {
            return Map.of();
        }
        Object contentObj = result.get("content");
        if (!(contentObj instanceof List<?> list)) {
            return (Map<String, Object>) SensitiveDataRedactor.redactDeep(result);
        }

        List<Object> sanitizedList = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> mapItem) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : mapItem.entrySet()) {
                    String key = Objects.toString(entry.getKey(), "");
                    Object val = entry.getValue();
                    if ("text".equals(key) && val instanceof String textVal) {
                        copy.put(key, SensitiveDataRedactor.redact(textVal));
                    } else {
                        copy.put(key, SensitiveDataRedactor.redactDeep(val));
                    }
                }
                sanitizedList.add(copy);
            } else {
                sanitizedList.add(SensitiveDataRedactor.redactDeep(item));
            }
        }

        Map<String, Object> newResult = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : result.entrySet()) {
            if ("content".equals(entry.getKey())) {
                newResult.put("content", sanitizedList);
            } else {
                newResult.put(entry.getKey(), SensitiveDataRedactor.redactDeep(entry.getValue()));
            }
        }
        return newResult;
    }
}
