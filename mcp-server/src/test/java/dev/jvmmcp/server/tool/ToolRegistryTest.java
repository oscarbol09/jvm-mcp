package dev.jvmmcp.server.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ToolRegistryTest {

    @Test
    void rejectsRepeatedHandlerWithoutChangingTheRegistry() {
        try (ToolRegistry registry = new ToolRegistry()) {
            ToolHandler handler =
                    new StubToolHandler(
                            List.of("tool"),
                            List.of(Map.of("name", "tool")),
                            (name, args) -> Map.of());
            registry.register(handler);

            assertThatThrownBy(() -> registry.register(handler))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Duplicate tool registration for: tool");
            assertThat(registry.getHandler("tool")).containsSame(handler);
            assertThat(registry.getToolsList()).containsExactly(Map.of("name", "tool"));
        }
    }

    @Test
    void rejectsCollisionsBeforeRegisteringAnyToolsFromTheNewHandler() {
        try (ToolRegistry registry = new ToolRegistry()) {
            ToolHandler original =
                    new StubToolHandler(
                            List.of("shared"),
                            List.of(Map.of("name", "shared")),
                            (name, args) -> Map.of("source", "original"));
            ToolHandler conflicting =
                    new StubToolHandler(
                            List.of("new", "shared"),
                            List.of(Map.of("name", "new"), Map.of("name", "shared")),
                            (name, args) -> Map.of("source", "replacement"));
            registry.register(original);

            assertThatThrownBy(() -> registry.register(conflicting))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Duplicate tool registration for: shared");
            assertThat(registry.getHandler("new")).isEmpty();
            assertThat(registry.execute("shared", Map.of())).containsEntry("source", "original");
            assertThat(registry.getToolsList()).containsExactly(Map.of("name", "shared"));
        }
    }

    @Test
    void rejectsDuplicateNamesWithinOneHandler() {
        try (ToolRegistry registry = new ToolRegistry()) {
            ToolHandler handler =
                    new StubToolHandler(
                            List.of("tool", "tool"),
                            List.of(Map.of("name", "tool")),
                            (name, args) -> Map.of());

            assertThatThrownBy(() -> registry.register(handler))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Duplicate tool registration for: tool");
            assertThat(registry.getHandler("tool")).isEmpty();
            assertThat(registry.getToolsList()).isEmpty();
        }
    }

    @Test
    void listsEachDefinitionOnceInFirstSeenOrder() {
        try (ToolRegistry registry = new ToolRegistry()) {
            Map<String, Object> first = Map.of("name", "first", "description", "original");
            Map<String, Object> second = Map.of("name", "second");
            registry.register(
                    new StubToolHandler(
                            List.of("first"),
                            List.of(first, Map.of("name", "first", "description", "duplicate")),
                            (name, args) -> Map.of()));
            registry.register(
                    new StubToolHandler(
                            List.of("second"),
                            List.of(first, second, second),
                            (name, args) -> Map.of()));

            assertThat(registry.getToolsList()).containsExactly(first, second);
            assertThat(registry.getToolsList()).containsExactly(first, second);
        }
    }

    @Test
    @DisplayName("register and getHandler returns correct handler for registered tool")
    void testRegisterAndLookup() {
        ToolRegistry registry = new ToolRegistry();
        ToolHandler handler =
                new StubToolHandler(
                        List.of("stub_tool1", "stub_tool2"),
                        List.of(Map.of("name", "stub_tool1"), Map.of("name", "stub_tool2")),
                        (name, args) ->
                                Map.of("content", List.of(Map.of("type", "text", "text", "ok"))));

        registry.register(handler);

        assertThat(registry.getHandler("stub_tool1")).contains(handler);
        assertThat(registry.getHandler("stub_tool2")).contains(handler);
        assertThat(registry.getHandler("non_existent")).isEmpty();
        assertThat(registry.getHandler(null)).isEmpty();
    }

    @Test
    @DisplayName("register handles null safely")
    void testRegisterNull() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(null);
        assertThat(registry.getToolsList()).isEmpty();
    }

    @Test
    @DisplayName("getToolsList aggregates all tool definitions across handlers in order")
    void testGetToolsList() {
        ToolRegistry registry = new ToolRegistry();
        ToolHandler handler1 =
                new StubToolHandler(
                        List.of("toolA"),
                        List.of(Map.of("name", "toolA")),
                        (name, args) -> Map.of());
        ToolHandler handler2 =
                new StubToolHandler(
                        List.of("toolB", "toolC"),
                        List.of(Map.of("name", "toolB"), Map.of("name", "toolC")),
                        (name, args) -> Map.of());

        registry.register(handler1);
        registry.register(handler2);

        List<Map<String, Object>> tools = registry.getToolsList();
        assertThat(tools).hasSize(3);
        assertThat(tools.get(0).get("name")).isEqualTo("toolA");
        assertThat(tools.get(1).get("name")).isEqualTo("toolB");
        assertThat(tools.get(2).get("name")).isEqualTo("toolC");
    }

    @Test
    @DisplayName("execute delegates to handler on success")
    void testExecuteSuccess() {
        ToolRegistry registry = new ToolRegistry();
        ToolHandler handler =
                new StubToolHandler(
                        List.of("greet"),
                        List.of(Map.of("name", "greet")),
                        (name, args) ->
                                Map.of(
                                        "content",
                                        List.of(
                                                Map.of(
                                                        "type",
                                                        "text",
                                                        "text",
                                                        "Hello " + args.get("name")))));
        registry.register(handler);

        Map<String, Object> result = registry.execute("greet", Map.of("name", "Dario"));
        assertThat(result.get("isError")).isNull();
        List<?> content = (List<?>) result.get("content");
        assertThat(content).hasSize(1);
        Map<?, ?> item = (Map<?, ?>) content.get(0);
        assertThat(item.get("text")).isEqualTo("Hello Dario");
    }

    @Test
    @DisplayName("execute returns error for unknown or null tool name")
    void testExecuteUnknownTool() {
        ToolRegistry registry = new ToolRegistry();

        Map<String, Object> result = registry.execute("unknown", Map.of());
        assertThat(result.get("isError")).isEqualTo(true);
        List<?> content = (List<?>) result.get("content");
        Map<?, ?> item = (Map<?, ?>) content.get(0);
        assertThat(item.get("text").toString()).contains("Unknown tool: unknown");

        Map<String, Object> nullResult = registry.execute(null, Map.of());
        assertThat(nullResult.get("isError")).isEqualTo(true);
        List<?> nullContent = (List<?>) nullResult.get("content");
        Map<?, ?> nullItem = (Map<?, ?>) nullContent.get(0);
        assertThat(nullItem.get("text").toString()).contains("Unknown tool: null");
    }

    @Test
    @DisplayName("execute catches exceptions from handler and formats error result")
    void testExecuteHandlerThrows() {
        ToolRegistry registry = new ToolRegistry();
        ToolHandler handler =
                new StubToolHandler(
                        List.of("failing"),
                        List.of(Map.of("name", "failing")),
                        (name, args) -> {
                            throw new IllegalStateException("Simulated explosion");
                        });
        registry.register(handler);

        Map<String, Object> result = registry.execute("failing", Map.of());
        assertThat(result.get("isError")).isEqualTo(true);
        List<?> content = (List<?>) result.get("content");
        Map<?, ?> item = (Map<?, ?>) content.get(0);
        assertThat(item.get("text").toString())
                .contains("Error executing tool: Simulated explosion");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "com/sun/tools/attach/VirtualMachine",
                "com.sun.tools.attach.VirtualMachine"
            })
    void missingAttachApiSuggestsFullJdk(String className) {
        ExecutionResult result =
                executeWithLogs(
                        (name, args) -> {
                            throw new NoClassDefFoundError(className);
                        });
        assertThat(result.text())
                .contains("JVM Attach API unavailable", className, "full JDK", "jdk.attach");
        assertThat(result.warning()).contains("NoClassDefFoundError", "jdk.attach");
    }

    @Test
    void missingAttachMethodDoesNotImplyMissingModule() {
        ExecutionResult result =
                executeWithLogs(
                        (name, args) -> {
                            throw new NoSuchMethodError(
                                    "com.sun.tools.attach.VirtualMachine.example()");
                        });
        assertThat(result.text())
                .contains("VirtualMachine.example()", "jdk.attach")
                .doesNotContain("module missing");
    }

    @Test
    void unrelatedLinkageErrorKeepsOriginalMessage() {
        ExecutionResult result =
                executeWithLogs(
                        (name, args) -> {
                            throw new NoClassDefFoundError("com/example/MissingClass");
                        });
        assertThat(result.text()).isEqualTo("Error executing tool: com/example/MissingClass");
        assertThat(result.warning()).contains("NoClassDefFoundError").doesNotContain("jdk.attach");
    }

    @Test
    void nullAndBlankMessagesFallBackToExceptionType() {
        ExecutionResult missing =
                executeWithLogs(
                        (name, args) -> {
                            throw new NullPointerException();
                        });
        assertThat(missing.text()).isEqualTo("Error executing tool: NullPointerException");
        assertThat(missing.warning()).contains("NullPointerException");

        ExecutionResult blank =
                executeWithLogs(
                        (name, args) -> {
                            throw new IllegalStateException("   ");
                        });
        assertThat(blank.text()).isEqualTo("Error executing tool: IllegalStateException");
        assertThat(blank.warning()).contains("IllegalStateException");
    }

    @Test
    void invalidArgumentsAreLoggedAtDebug() {
        ExecutionResult result =
                executeWithLogs(
                        (name, args) -> {
                            throw new IllegalArgumentException("Missing required argument: pid");
                        });
        assertThat(result.text()).isEqualTo("Error executing tool: Missing required argument: pid");
        assertThat(result.log().getLevel()).isEqualTo(Level.FINE);
        assertThat(result.log().getMessage())
                .contains("IllegalArgumentException")
                .doesNotContain("Missing required argument: pid");
    }

    @Test
    @DisplayName("execute automatically scrubs sensitive tokens and credentials from tool output")
    void testExecuteRedactsSensitiveDataInContent() {
        ToolRegistry registry = new ToolRegistry();
        ToolHandler handler =
                new StubToolHandler(
                        List.of("secret_tool"),
                        List.of(Map.of("name", "secret_tool")),
                        (name, args) ->
                                Map.of(
                                        "content",
                                        List.of(
                                                Map.of(
                                                        "type",
                                                        "text",
                                                        "text",
                                                        "Found connection"
                                                                + " jdbc:postgresql://postgres:myPass123@localhost/db"
                                                                + " with token=xyz789"))));
        registry.register(handler);

        Map<String, Object> result = registry.execute("secret_tool", Map.of());
        assertThat(result.get("isError")).isNull();
        List<?> content = (List<?>) result.get("content");
        Map<?, ?> item = (Map<?, ?>) content.get(0);
        String text = item.get("text").toString();
        assertThat(text)
                .contains("jdbc:postgresql://postgres:***@localhost/db")
                .contains("token=***")
                .doesNotContain("myPass123")
                .doesNotContain("xyz789");
    }

    @Test
    @DisplayName("execute scrubs sensitive credentials from error messages")
    void testExecuteRedactsSensitiveDataInError() {
        ExecutionResult result =
                executeWithLogs(
                        (name, args) -> {
                            throw new IllegalStateException(
                                    "Authentication failed for token=secretApiToken456");
                        });
        assertThat(result.text()).contains("token=***").doesNotContain("secretApiToken456");
        assertThat(result.warning())
                .contains("IllegalStateException")
                .doesNotContain("token=", "secretApiToken456");
    }

    @Test
    void registeredCustomToolNameIsLoggedWithoutExceptionMessage() {
        String credential = "demoCredential518";
        ExecutionResult result =
                executeWithLogs(
                        "custom_diagnostic_tool",
                        (name, args) -> {
                            throw new IllegalStateException(
                                    "Rejected [" + credential + "]\nsecond line");
                        });
        assertThat(result.warning())
                .isEqualTo(
                        "Tool execution failed for custom_diagnostic_tool (IllegalStateException)");
    }

    @Test
    void attachLogsUseOnlyFixedGuidance() {
        ExecutionResult result =
                executeWithLogs(
                        (name, args) -> {
                            throw new NoClassDefFoundError(
                                    "com/sun/tools/attach/VirtualMachine [demoCredential518] token=testToken518");
                        });
        assertThat(result.warning())
                .contains("list_jvms", "NoClassDefFoundError", "jdk.attach")
                .doesNotContain("demoCredential518", "VirtualMachine", "testToken518");
        assertThat(result.text()).contains("token=***", "full JDK").doesNotContain("testToken518");
    }

    @Test
    @DisplayName("execute terminates and flags error when tool execution times out")
    void testExecuteTimesOutOnHungTool() {
        ToolRegistry registry = new ToolRegistry(java.time.Duration.ofMillis(200));
        ToolHandler handler =
                new StubToolHandler(
                        List.of("hung_tool"),
                        List.of(Map.of("name", "hung_tool")),
                        (name, args) -> {
                            Thread.sleep(1000);
                            return Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "done")));
                        });
        registry.register(handler);

        Map<String, Object> result = registry.execute("hung_tool", Map.of());
        assertThat(result.get("isError")).isEqualTo(true);
        List<?> content = (List<?>) result.get("content");
        Map<?, ?> item = (Map<?, ?>) content.get(0);
        assertThat(item.get("text").toString()).contains("Tool execution timed out");
    }

    @Test
    @DisplayName("execute interrupts the handler thread when the tool times out")
    void testTimeoutInterruptsHandlerThread() throws Exception {
        ToolRegistry registry = new ToolRegistry(java.time.Duration.ofMillis(500));
        AtomicReference<Thread> handlerThread = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ToolHandler handler =
                new StubToolHandler(
                        List.of("hung_tool"),
                        List.of(Map.of("name", "hung_tool")),
                        (name, args) -> {
                            handlerThread.set(Thread.currentThread());
                            started.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                interrupted.countDown();
                                throw e;
                            }
                            return Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "done")));
                        });
        registry.register(handler);

        try {
            Map<String, Object> result = registry.execute("hung_tool", Map.of());

            assertThat(result.get("isError")).isEqualTo(true);
            List<?> content = (List<?>) result.get("content");
            Map<?, ?> item = (Map<?, ?>) content.get(0);
            assertThat(item.get("text").toString()).contains("Tool execution timed out");

            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            Thread thread = handlerThread.get();
            assertThat(thread).isNotNull();

            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(thread.isInterrupted()).isTrue();
        } finally {
            release.countDown();
            registry.close();
        }
    }

    @Test
    @DisplayName("execute rejects with isError when the concurrency limit is saturated")
    void testConcurrencyLimitRejectsExcessExecutions() throws Exception {
        ToolRegistry registry = new ToolRegistry(java.time.Duration.ofSeconds(5), 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();

        ToolHandler handler =
                new StubToolHandler(
                        List.of("limited_tool"),
                        List.of(Map.of("name", "limited_tool")),
                        (name, args) -> {
                            invocations.incrementAndGet();
                            started.countDown();
                            release.await();
                            return Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "done")));
                        });
        registry.register(handler);

        Thread first = new Thread(() -> registry.execute("limited_tool", Map.of()));
        first.start();

        try {
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            Map<String, Object> rejected = registry.execute("limited_tool", Map.of());
            assertThat(rejected.get("isError")).isEqualTo(true);
            List<?> content = (List<?>) rejected.get("content");
            Map<?, ?> item = (Map<?, ?>) content.get(0);
            assertThat(item.get("text").toString()).contains("concurrency limit");
            assertThat(invocations.get()).isEqualTo(1);

            release.countDown();
            first.join(2000);
            assertThat(first.isAlive()).isFalse();

            Map<String, Object> accepted = registry.execute("limited_tool", Map.of());
            assertThat(accepted.get("isError")).isNull();
            assertThat(invocations.get()).isEqualTo(2);
        } finally {
            release.countDown();
            registry.close();
        }
    }

    @Test
    @DisplayName("execute restores the interrupt flag when the calling thread is interrupted")
    void testExecuteRestoresInterruptFlagOnCallerThread() throws Exception {
        ToolRegistry registry = new ToolRegistry(java.time.Duration.ofSeconds(10));
        AtomicReference<Map<String, Object>> callerResult = new AtomicReference<>();
        AtomicReference<Boolean> callerInterruptFlag = new AtomicReference<>();
        CountDownLatch handlerStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ToolHandler handler =
                new StubToolHandler(
                        List.of("blocking_tool"),
                        List.of(Map.of("name", "blocking_tool")),
                        (name, args) -> {
                            handlerStarted.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw e;
                            }
                            return Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "done")));
                        });
        registry.register(handler);

        Thread caller =
                new Thread(
                        () -> {
                            Map<String, Object> result =
                                    registry.execute("blocking_tool", Map.of());
                            callerResult.set(result);
                            callerInterruptFlag.set(Thread.currentThread().isInterrupted());
                        });
        caller.start();

        try {
            assertThat(handlerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            caller.interrupt();
            caller.join(2000);

            assertThat(caller.isAlive()).isFalse();
            assertThat(callerResult.get()).isNotNull();
            assertThat(callerResult.get().get("isError")).isEqualTo(true);
            assertThat(callerInterruptFlag.get()).isNotNull();
            assertThat(callerInterruptFlag.get()).isTrue();
        } finally {
            release.countDown();
            registry.close();
        }
    }

    @Test
    @DisplayName("close shuts down the virtual thread executor service")
    void testCloseShutsDownExecutor() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        java.lang.reflect.Field field = ToolRegistry.class.getDeclaredField("executorService");
        field.setAccessible(true);
        java.util.concurrent.ExecutorService es =
                (java.util.concurrent.ExecutorService) field.get(registry);
        assertThat(es.isShutdown()).isFalse();

        registry.close();
        assertThat(es.isShutdown()).isTrue();
    }

    @Test
    @DisplayName("execute returns an error when the registry is closed")
    void testExecuteAfterCloseReturnsError() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(
                new StubToolHandler(
                        List.of("closed_tool"),
                        List.of(Map.of("name", "closed_tool")),
                        (name, args) -> Map.of("unexpected", "executed")));

        registry.close();

        Map<String, Object> result = registry.execute("closed_tool", Map.of());
        assertThat(result.get("isError")).isEqualTo(true);
        List<?> content = (List<?>) result.get("content");
        Map<?, ?> item = (Map<?, ?>) content.get(0);
        assertThat(item.get("text")).isEqualTo("Tool registry is closed");
    }

    @Test
    @DisplayName("timeout does not release a concurrency permit while the worker is still running")
    void testTimeoutKeepsPermitUntilWorkerStops() throws Exception {
        ToolRegistry registry = new ToolRegistry(java.time.Duration.ofMillis(200), 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        AtomicReference<Map<String, Object>> firstResult = new AtomicReference<>();

        ToolHandler handler =
                new StubToolHandler(
                        List.of("blocking_tool"),
                        List.of(Map.of("name", "blocking_tool")),
                        (name, args) -> {
                            invocations.incrementAndGet();
                            started.countDown();
                            boolean interrupted = false;
                            while (true) {
                                try {
                                    release.await();
                                    break;
                                } catch (InterruptedException e) {
                                    interrupted = true;
                                }
                            }
                            if (interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            finished.countDown();
                            return Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "done")));
                        });
        registry.register(handler);

        Thread caller =
                new Thread(() -> firstResult.set(registry.execute("blocking_tool", Map.of())));
        caller.start();

        try {
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            caller.join(2000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(firstResult.get()).isNotNull();
            assertThat(firstResult.get().get("isError")).isEqualTo(true);

            Map<String, Object> rejected = registry.execute("blocking_tool", Map.of());
            assertThat(rejected.get("isError")).isEqualTo(true);
            assertThat(invocations.get()).isEqualTo(1);

            release.countDown();
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();

            Map<String, Object> accepted = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                accepted = registry.execute("blocking_tool", Map.of());
                if (!Boolean.TRUE.equals(accepted.get("isError"))) {
                    break;
                }
                Thread.yield();
            }
            assertThat(accepted).isNotNull();
            assertThat(accepted.get("isError")).isNull();
            assertThat(invocations.get()).isEqualTo(2);
        } finally {
            release.countDown();
            caller.join(2000);
            registry.close();
        }
    }

    @Test
    @DisplayName("execute performs deep redaction on complex nested maps and lists")
    void testExecuteDeepRedaction() {
        try (ToolRegistry registry = new ToolRegistry()) {
            ToolHandler handler =
                    new StubToolHandler(
                            List.of("nested_tool"),
                            List.of(Map.of("name", "nested_tool")),
                            (name, args) ->
                                    Map.of(
                                            "content",
                                                    List.of(
                                                            Map.of(
                                                                    "type",
                                                                    "nested",
                                                                    "metadata",
                                                                    Map.of(
                                                                            "secretKey",
                                                                                    "superSecretPass",
                                                                            "connectionString",
                                                                                    "jdbc:postgresql://user:pass123@localhost:5432/db",
                                                                            "headers",
                                                                                    List.of(
                                                                                            "Bearer"
                                                                                                    + " secretTokenXYZ",
                                                                                            "normal-header")))),
                                            "extraInfo", Map.of("api_key", "sk-1234567890abcdef"),
                                            "nestedSet",
                                                    Set.of(
                                                            Map.of(
                                                                    "password",
                                                                    "setSecret",
                                                                    "name",
                                                                    "db"))));
            registry.register(handler);

            Map<String, Object> result = registry.execute("nested_tool", Map.of());
            assertThat(result.get("isError")).isNull();

            List<?> content = (List<?>) result.get("content");
            Map<?, ?> item = (Map<?, ?>) content.get(0);
            Map<?, ?> metadata = (Map<?, ?>) item.get("metadata");
            assertThat(metadata.get("secretKey")).isEqualTo("***");
            assertThat(metadata.get("connectionString"))
                    .isEqualTo("jdbc:postgresql://user:***@localhost:5432/db");

            List<?> headers = (List<?>) metadata.get("headers");
            assertThat(headers.get(0)).isEqualTo("Bearer ***");
            assertThat(headers.get(1)).isEqualTo("normal-header");

            Map<?, ?> extraInfo = (Map<?, ?>) result.get("extraInfo");
            assertThat(extraInfo.get("api_key")).isEqualTo("***");
            assertThat(result.get("nestedSet"))
                    .isEqualTo(Set.of(Map.of("password", "***", "name", "db")));
        }
    }

    @Test
    @DisplayName(
            "execute rejects unknown arguments when inputSchema sets additionalProperties false")
    void rejectsUnknownArgumentsWhenClosedSchema() {
        try (ToolRegistry registry = new ToolRegistry()) {
            AtomicInteger calls = new AtomicInteger();
            registry.register(
                    new StubToolHandler(
                            List.of("get_heap_histogram", "list_jvms"),
                            List.of(
                                    Map.of(
                                            "name",
                                            "get_heap_histogram",
                                            "inputSchema",
                                            Map.of(
                                                    "type",
                                                    "object",
                                                    "additionalProperties",
                                                    false,
                                                    "properties",
                                                    Map.of(
                                                            "pid",
                                                            Map.of("type", "integer"),
                                                            "liveOnly",
                                                            Map.of("type", "boolean")),
                                                    "required",
                                                    List.of("pid"))),
                                    Map.of(
                                            "name",
                                            "list_jvms",
                                            "inputSchema",
                                            Map.of(
                                                    "type",
                                                    "object",
                                                    "additionalProperties",
                                                    false,
                                                    "properties",
                                                    Map.of(),
                                                    "required",
                                                    List.of()))),
                            (name, args) -> {
                                calls.incrementAndGet();
                                return Map.of(
                                        "content",
                                        List.of(Map.of("type", "text", "text", "executed")));
                            }));

            Map<String, Object> typoResult =
                    registry.execute("get_heap_histogram", Map.of("pid", 123, "live_only", false));
            assertThat(typoResult).containsEntry("isError", true);
            assertThat(typoResult.get("content").toString())
                    .contains("live_only")
                    .contains("pid")
                    .contains("liveOnly");
            assertThat(calls.get()).isZero();

            Map<String, Object> noArgToolResult = registry.execute("list_jvms", Map.of("extra", 1));
            assertThat(noArgToolResult).containsEntry("isError", true);
            assertThat(noArgToolResult.get("content").toString()).contains("extra");
            assertThat(calls.get()).isZero();

            Map<String, Object> validResult =
                    registry.execute("get_heap_histogram", Map.of("pid", 123, "liveOnly", false));
            assertThat(validResult.get("isError")).isNull();
            assertThat(calls.get()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName(
            "recovers concurrency permit after abandonedPermitGrace when a hung worker ignores"
                    + " interrupt")
    void testRecoverAbandonedPermitAfterGraceWhenWorkerIgnoresInterrupt() throws Exception {
        ToolRegistry registry = new ToolRegistry(Duration.ofMillis(80), 1, Duration.ofMillis(150));
        CountDownLatch wedgedStarted = new CountDownLatch(1);
        CountDownLatch releaseWedged = new CountDownLatch(1);
        CountDownLatch wedgedFinished = new CountDownLatch(1);
        CountDownLatch fastBlockedStarted = new CountDownLatch(1);
        CountDownLatch releaseFastBlocked = new CountDownLatch(1);

        registry.register(
                new StubToolHandler(
                        List.of("wedged_tool", "fast_tool", "blocking_tool"),
                        List.of(
                                Map.of("name", "wedged_tool"),
                                Map.of("name", "fast_tool"),
                                Map.of("name", "blocking_tool")),
                        (name, args) -> {
                            if ("wedged_tool".equals(name)) {
                                wedgedStarted.countDown();
                                while (true) {
                                    try {
                                        releaseWedged.await();
                                        break;
                                    } catch (InterruptedException ignored) {
                                        // Simulate a worker ignoring interruption.
                                    }
                                }
                                wedgedFinished.countDown();
                                return Map.of(
                                        "content",
                                        List.of(Map.of("type", "text", "text", "wedged-done")));
                            }
                            if ("blocking_tool".equals(name)) {
                                fastBlockedStarted.countDown();
                                releaseFastBlocked.await();
                                return Map.of(
                                        "content",
                                        List.of(Map.of("type", "text", "text", "blocking-done")));
                            }
                            return Map.of("content", List.of(Map.of("type", "text", "text", "ok")));
                        }));

        try {
            Map<String, Object> timedOut = registry.execute("wedged_tool", Map.of());
            assertThat(wedgedStarted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(timedOut).containsEntry("isError", true);
            assertThat(timedOut.get("content").toString()).contains("Tool execution timed out");

            // Immediately after timeout, before grace expires, permit is still held.
            Map<String, Object> rejectedDuringGrace = registry.execute("fast_tool", Map.of());
            assertThat(rejectedDuringGrace).containsEntry("isError", true);
            assertThat(rejectedDuringGrace.get("content").toString()).contains("concurrency limit");

            // After abandonedPermitGrace elapses, the permit is recovered.
            await().atMost(Duration.ofSeconds(3))
                    .untilAsserted(
                            () -> {
                                Map<String, Object> recovered =
                                        registry.execute("fast_tool", Map.of());
                                assertThat(recovered.get("isError")).isNull();
                            });

            // Release the wedged worker and verify its finally block does NOT double-release.
            releaseWedged.countDown();
            assertThat(wedgedFinished.await(2, TimeUnit.SECONDS)).isTrue();

            Thread holder = new Thread(() -> registry.execute("blocking_tool", Map.of()));
            holder.start();
            assertThat(fastBlockedStarted.await(2, TimeUnit.SECONDS)).isTrue();

            Map<String, Object> secondRejected = registry.execute("fast_tool", Map.of());
            assertThat(secondRejected).containsEntry("isError", true);
            assertThat(secondRejected.get("content").toString()).contains("concurrency limit");

            releaseFastBlocked.countDown();
            holder.join(2000);
        } finally {
            releaseWedged.countDown();
            releaseFastBlocked.countDown();
            registry.close();
        }
    }

    @Test
    @DisplayName("close shuts down abandonment watcher executor promptly")
    void testCloseShutsDownAbandonmentWatcherCleanly() throws Exception {
        ToolRegistry registry = new ToolRegistry(Duration.ofMillis(80), 1, Duration.ofSeconds(30));
        CountDownLatch release = new CountDownLatch(1);
        registry.register(
                new StubToolHandler(
                        List.of("wedged_tool"),
                        List.of(Map.of("name", "wedged_tool")),
                        (name, args) -> {
                            while (true) {
                                try {
                                    release.await();
                                    break;
                                } catch (InterruptedException ignored) {
                                    // Simulate hung worker.
                                }
                            }
                            return Map.of();
                        }));

        try {
            Map<String, Object> timedOut = registry.execute("wedged_tool", Map.of());
            assertThat(timedOut).containsEntry("isError", true);

            java.lang.reflect.Field field =
                    ToolRegistry.class.getDeclaredField("abandonmentWatcherExecutor");
            field.setAccessible(true);
            ExecutorService watcherExecutor = (ExecutorService) field.get(registry);
            assertThat(watcherExecutor.isShutdown()).isFalse();

            long startNanos = System.nanoTime();
            registry.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(watcherExecutor.isShutdown()).isTrue();
            assertThat(elapsedMs).isLessThan(5000L);
        } finally {
            release.countDown();
            registry.close();
        }
    }

    private record ExecutionResult(String text, LogRecord log) {
        String warning() {
            assertThat(log.getLevel()).isEqualTo(Level.WARNING);
            return log.getMessage();
        }
    }

    private static ExecutionResult executeWithLogs(ToolExecutor executor) {
        return executeWithLogs("list_jvms", executor);
    }

    private static ExecutionResult executeWithLogs(String toolName, ToolExecutor executor) {
        Logger julLogger = Logger.getLogger(ToolRegistry.class.getName());
        Level previousLevel = julLogger.getLevel();
        boolean previousUseParentHandlers = julLogger.getUseParentHandlers();
        List<LogRecord> records = new ArrayList<>();
        Handler handler =
                new Handler() {
                    @Override
                    public void publish(LogRecord record) {
                        records.add(record);
                    }

                    @Override
                    public void flush() {}

                    @Override
                    public void close() {}
                };
        julLogger.setUseParentHandlers(false);
        julLogger.setLevel(Level.ALL);
        julLogger.addHandler(handler);
        try (ToolRegistry registry = new ToolRegistry()) {
            registry.register(new StubToolHandler(List.of(toolName), List.of(), executor));
            Map<String, Object> result = registry.execute(toolName, Map.of());
            assertThat(result).containsEntry("isError", true);
            List<?> content = (List<?>) result.get("content");
            Map<?, ?> item = (Map<?, ?>) content.get(0);
            assertThat(records).hasSize(1);
            LogRecord log = records.get(0);
            assertThat(log.getThrown()).isNull();
            assertThat(log.getParameters()).isNullOrEmpty();
            return new ExecutionResult((String) item.get("text"), log);
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previousLevel);
            julLogger.setUseParentHandlers(previousUseParentHandlers);
        }
    }

    private static class StubToolHandler implements ToolHandler {
        private final List<String> names;
        private final List<Map<String, Object>> defs;
        private final ToolExecutor executor;

        StubToolHandler(List<String> names, List<Map<String, Object>> defs, ToolExecutor executor) {
            this.names = names;
            this.defs = defs;
            this.executor = executor;
        }

        @Override
        public List<String> toolNames() {
            return names;
        }

        @Override
        public List<Map<String, Object>> toolDefinitions() {
            return defs;
        }

        @Override
        public Map<String, Object> execute(String toolName, Map<String, Object> arguments)
                throws Exception {
            return executor.run(toolName, arguments);
        }
    }

    @FunctionalInterface
    private interface ToolExecutor {
        Map<String, Object> run(String name, Map<String, Object> args) throws Exception;
    }
}
