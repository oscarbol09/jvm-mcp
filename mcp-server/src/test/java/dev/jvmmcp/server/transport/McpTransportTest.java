package dev.jvmmcp.server.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import dev.jvmmcp.server.protocol.McpDispatcher;
import dev.jvmmcp.server.tool.ToolHandler;
import dev.jvmmcp.server.tool.ToolRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class McpTransportTest {

    @Test
    @DisplayName(
            "cancelling an active request interrupts its tool, releases capacity and omits its response")
    void cancellationInterruptsToolAndFreesCapacity() throws Exception {
        CountDownLatch started = new CountDownLatch(8);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ToolRegistry registry = new ToolRegistry(Duration.ofSeconds(15));
                PipedInputStream in = new PipedInputStream();
                PrintStream requests =
                        new PrintStream(new PipedOutputStream(in), true, StandardCharsets.UTF_8)) {
            registry.register(
                    new ToolHandler() {
                        @Override
                        public List<String> toolNames() {
                            return List.of("slow", "fast");
                        }

                        @Override
                        public List<Map<String, Object>> toolDefinitions() {
                            return List.of();
                        }

                        @Override
                        public Map<String, Object> execute(String name, Map<String, Object> args)
                                throws Exception {
                            if ("slow".equals(name)) {
                                started.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    if (Integer.valueOf(1).equals(args.get("request"))) {
                                        interrupted.countDown();
                                    }
                                    throw e;
                                }
                            }
                            return Map.of("content", List.of(Map.of("type", "text", "text", name)));
                        }
                    });

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            McpTransport transport = new McpTransport(new McpDispatcher(registry));
            Thread server = Thread.ofVirtual().start(() -> transport.start(in, out));
            try {
                for (int id = 1; id <= 8; id++) {
                    requests.println(
                            "{\"jsonrpc\":\"2.0\",\"id\":"
                                    + id
                                    + ",\"method\":\"tools/call\",\"params\":{\"name\":\"slow\",\"arguments\":{\"request\":"
                                    + id
                                    + "}}}");
                }
                assertThat(started.await(5, TimeUnit.SECONDS))
                        .as("all tool slots occupied")
                        .isTrue();
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
                assertThat(interrupted.await(5, TimeUnit.SECONDS))
                        .as("the matching tool was interrupted")
                        .isTrue();
                await().atMost(Duration.ofSeconds(5))
                        .untilAsserted(
                                () ->
                                        assertThat(registry.execute("fast", Map.of()))
                                                .doesNotContainKey("isError"));
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"fast\"}}");
                await().atMost(Duration.ofSeconds(5))
                        .until(() -> out.toString(StandardCharsets.UTF_8).contains("\"id\":9"));
                assertThat(out.toString(StandardCharsets.UTF_8))
                        .contains("\"text\":\"fast\"")
                        .doesNotContain("\"id\":1,");
            } finally {
                release.countDown();
                requests.close();
                server.join(5000);
            }
            assertThat(server.isAlive()).isFalse();
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("\"id\":1,");
        }
    }

    @Test
    @DisplayName("start processes lines and writes responses to output stream")
    void testStartProcessingLines() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry, "test-mcp", "1.0.0");
        McpTransport transport = new McpTransport(dispatcher);

        String input = "\n   \n{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n";
        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, out);
        assertThat(exitCode).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).trim()).contains("\"result\":{}");
    }

    @Test
    @DisplayName("start with default System.out")
    void testStartDefaultSystemOut() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        ByteArrayInputStream in =
                new ByteArrayInputStream(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                                .getBytes(StandardCharsets.UTF_8));
        PrintStream originalOut = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out));
            int exitCode = transport.start(in);
            assertThat(exitCode).isZero();
            assertThat(out.toString().trim()).contains("\"result\":{}");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("handles exception in worker thread when dispatcher throws unexpected error")
    void testWorkerThreadCatchesException() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher =
                new McpDispatcher(registry) {
                    @Override
                    public Optional<Object> dispatch(String line) {
                        throw new RuntimeException("Unexpected dispatcher fault");
                    }
                };
        McpTransport transport = new McpTransport(dispatcher);

        ByteArrayInputStream in =
                new ByteArrayInputStream(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                                .getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, (java.io.OutputStream) out);
        assertThat(exitCode).isZero();
        assertThat(out.toString().trim())
                .contains("-32603", "\"id\":1")
                .doesNotContain("Unexpected dispatcher fault");
    }

    @Test
    @DisplayName("start returns 1 when input stream throws fatal error")
    void testStartFatalError() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        InputStream failingIn =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("Stream failed fatally");
                    }
                };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int exitCode = transport.start(failingIn, out);
        assertThat(exitCode).isEqualTo(1);
    }

    @Test
    @DisplayName("sendResponse ignores null response map")
    void testSendResponseNull() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        java.io.PrintStream printStream = new java.io.PrintStream(out);
        transport.sendResponse(printStream, null);
        assertThat(out.toString()).isEmpty();
    }

    @Test
    @DisplayName("rejects oversized lines exceeding maximum byte threshold")
    void testRejectsOversizedLines() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        // Build a line exceeding 4MB
        String largePadding = "a".repeat(4 * 1024 * 1024 + 10);
        ByteArrayInputStream in =
                new ByteArrayInputStream((largePadding + "\n").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, out);
        assertThat(exitCode).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("-32700");
    }

    @Test
    @DisplayName("start wraps non-UTF8 PrintStream to force UTF-8 output")
    void testStartForcesUtf8PrintStream() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        ByteArrayInputStream in =
                new ByteArrayInputStream(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                                .getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream isoStream =
                new PrintStream(out, true, java.nio.charset.StandardCharsets.ISO_8859_1);

        int exitCode = transport.start(in, (java.io.OutputStream) isoStream);
        assertThat(exitCode).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("\"result\":{}");
    }

    @Test
    @DisplayName(
            "start serializes non-empty JSON-RPC batch arrays and omits notification-only batches")
    void testBatchTransportHandling() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry, "test-mcp", "1.0.0");
        McpTransport transport = new McpTransport(dispatcher);

        String input =
                "[{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}]\n"
                        + "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
                        + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\"}]\n";
        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, out);
        assertThat(exitCode).isZero();
        String[] lines = out.toString(StandardCharsets.UTF_8).trim().split("\\R");
        assertThat(lines).hasSize(1);
        assertThat(lines[0])
                .startsWith("[")
                .contains("\"id\":1", "\"id\":2", "\"protocolVersion\"");
    }

    @Test
    @DisplayName("start rejects non-RFC-8259 control whitespace with -32700 parse error")
    void testNonJsonWhitespaceReturnsParseError() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry, "test-mcp", "1.0.0");
        McpTransport transport = new McpTransport(dispatcher);

        ByteArrayInputStream in =
                new ByteArrayInputStream("\u000B\n".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, out);
        assertThat(exitCode).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).trim()).contains("-32700");
    }

    @Test
    @DisplayName("rejects malformed UTF-8 lines with -32700 Parse error and keeps processing")
    void testRejectsInvalidUtf8LineAndContinues() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        byte[] invalidLine = new byte[] {'{', (byte) 0xFF, '}', '\n'};
        byte[] pingLine =
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}\n"
                        .getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[invalidLine.length + pingLine.length];
        System.arraycopy(invalidLine, 0, combined, 0, invalidLine.length);
        System.arraycopy(pingLine, 0, combined, invalidLine.length, pingLine.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int exitCode = transport.start(new ByteArrayInputStream(combined), out);

        assertThat(exitCode).isZero();
        String output = out.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("-32700").contains("\"id\":2").contains("\"result\":{}");
    }

    @Test
    @DisplayName("handles Error Throwables in worker thread and keeps serving subsequent requests")
    void testWorkerThreadCatchesThrowableError() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher =
                new McpDispatcher(registry) {
                    @Override
                    public Optional<Object> dispatch(String line) {
                        if (line.contains("\"id\":1")) {
                            throw new LinkageError("missing native library");
                        }
                        return super.dispatch(line);
                    }
                };
        McpTransport transport = new McpTransport(dispatcher);

        String input =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}\n";
        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, (java.io.OutputStream) out);
        assertThat(exitCode).isZero();
        String output = out.toString(StandardCharsets.UTF_8);
        assertThat(output)
                .contains("-32603", "\"id\":1", "\"id\":2", "\"result\":{}")
                .doesNotContain("missing native library");
    }

    @Test
    @DisplayName("start reuses UTF-8 PrintStream passed as OutputStream")
    void testStartReusesUtf8PrintStream() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        ByteArrayInputStream in =
                new ByteArrayInputStream(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                                .getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OutputStream utf8PrintStream = new PrintStream(out, true, StandardCharsets.UTF_8);

        int exitCode = transport.start(in, utf8PrintStream);
        assertThat(exitCode).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).trim()).contains("\"result\":{}");
    }

    @Test
    @DisplayName("start skips blank lines containing spaces, tabs, and carriage returns")
    void testStartSkipsJsonBlankWhitespaceVariants() {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        McpTransport transport = new McpTransport(dispatcher);

        String input = "\t  \n\r\r\n \t\r\n{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n";
        ByteArrayInputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exitCode = transport.start(in, out);
        assertThat(exitCode).isZero();
        String[] lines = out.toString(StandardCharsets.UTF_8).trim().split("\\R");
        assertThat(lines).hasSize(1);
        assertThat(lines[0]).contains("\"id\":1", "\"result\":{}");
    }

    @Test
    @DisplayName("start with customExecutor executes requests without shutting down the executor")
    void testStartWithCustomExecutorDoesNotShutDownExecutor() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        McpDispatcher dispatcher = new McpDispatcher(registry);
        ExecutorService delegate = Executors.newSingleThreadExecutor();
        ExecutorService customExecutor = spy(delegate);
        try {
            McpTransport transport = new McpTransport(dispatcher, customExecutor);
            String input =
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                            + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}\n";
            ByteArrayInputStream in =
                    new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream out = new ByteArrayOutputStream();

            int exitCode = transport.start(in, out);
            assertThat(exitCode).isZero();
            verify(customExecutor, never()).shutdown();
            verify(customExecutor, never()).shutdownNow();
            verify(customExecutor, never()).awaitTermination(anyLong(), any());

            // Drain submitted tasks before asserting output frames.
            delegate.shutdown();
            delegate.awaitTermination(5, TimeUnit.SECONDS);
            assertThat(out.toString(StandardCharsets.UTF_8))
                    .contains("\"id\":1", "\"id\":2", "\"result\":{}");
        } finally {
            delegate.shutdownNow();
        }
    }
}
