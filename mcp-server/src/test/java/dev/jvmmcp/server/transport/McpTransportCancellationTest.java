package dev.jvmmcp.server.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.jvmmcp.core.util.SimpleJson;
import dev.jvmmcp.server.protocol.McpDispatcher;
import dev.jvmmcp.server.tool.ToolHandler;
import dev.jvmmcp.server.tool.ToolRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class McpTransportCancellationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void queuedCancellationDistinguishesTypesAndAllowsReuse() throws Exception {
        String input =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1.0}}\n"
                        + "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":7}}\n"
                        + "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"ping\"}\n"
                        + "{\"jsonrpc\":\"1.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":8}}\n"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":8,\"reason\":42}}\n"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":true}}\n";
        String output = runQueued(input);
        List<Object> ids =
                output.lines()
                        .map(SimpleJson::parse)
                        .<Object>map(value -> ((Map<?, ?>) value).get("id"))
                        .toList();
        assertThat(ids).containsExactly("1", 7, 8, null);
    }

    @Test
    void cancellationWithinBatchSuppressesOnlyItsOwnResponse() throws Exception {
        String input =
                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"},"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}},"
                        + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}]\n";
        String output = runQueued(input);
        assertThat(output.lines()).hasSize(1);
        assertThat(SimpleJson.parse(output))
                .isEqualTo(List.of(Map.of("jsonrpc", "2.0", "id", 2, "result", Map.of())));
    }

    @Test
    void cancelAnActiveBatchItemAndContinueTheBatch() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        try (ToolRegistry registry = new ToolRegistry();
                PipedInputStream in = new PipedInputStream();
                PrintStream requests =
                        new PrintStream(new PipedOutputStream(in), true, StandardCharsets.UTF_8)) {
            registry.register(
                    new ToolHandler() {
                        @Override
                        public List<String> toolNames() {
                            return List.of("slow");
                        }

                        @Override
                        public List<Map<String, Object>> toolDefinitions() {
                            return List.of();
                        }

                        @Override
                        public Map<String, Object> execute(String name, Map<String, Object> args)
                                throws Exception {
                            started.countDown();
                            try {
                                new CountDownLatch(1).await();
                            } catch (InterruptedException e) {
                                interrupted.countDown();
                                throw e;
                            }
                            return Map.of();
                        }
                    });
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread server =
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            new McpTransport(new McpDispatcher(registry))
                                                    .start(in, out));
            try {
                requests.println(
                        "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}},{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}]");
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
                assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
                await().atMost(TIMEOUT)
                        .until(() -> !out.toString(StandardCharsets.UTF_8).isEmpty());
            } finally {
                requests.close();
                server.join(5000);
            }
            assertThat(server.isAlive()).isFalse();
            assertThat(SimpleJson.parse(out.toString(StandardCharsets.UTF_8)))
                    .isEqualTo(List.of(Map.of("jsonrpc", "2.0", "id", 2, "result", Map.of())));
        }
    }

    @Test
    void ignoresUnknownAndLateCancellationWithoutPoisoningReusedIds() throws Exception {
        try (ToolRegistry registry = new ToolRegistry();
                PipedInputStream in = new PipedInputStream();
                PrintStream requests =
                        new PrintStream(new PipedOutputStream(in), true, StandardCharsets.UTF_8)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread server =
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            new McpTransport(new McpDispatcher(registry))
                                                    .start(in, out));
            String cancel =
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":4}}";
            String ping = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}";
            try {
                requests.println(cancel);
                requests.println(ping);
                await().atMost(TIMEOUT)
                        .until(() -> out.toString(StandardCharsets.UTF_8).lines().count() == 1);
                requests.println(cancel);
                requests.println(ping);
                await().atMost(TIMEOUT)
                        .until(() -> out.toString(StandardCharsets.UTF_8).lines().count() == 2);
            } finally {
                requests.close();
                server.join(5000);
            }
            assertThat(server.isAlive()).isFalse();
            assertThat(out.toString(StandardCharsets.UTF_8).lines())
                    .allMatch(line -> line.contains("\"id\":4"));
        }
    }

    @Test
    void suppressesLateResponseWhenDispatchIgnoresInterruption() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ToolRegistry registry =
                        new ToolRegistry() {
                            @Override
                            public Map<String, Object> execute(
                                    String name, Map<String, Object> args) {
                                started.countDown();
                                while (true) {
                                    try {
                                        release.await();
                                        return Map.of("content", List.of());
                                    } catch (InterruptedException e) {
                                        interrupted.countDown();
                                    }
                                }
                            }
                        };
                PipedInputStream in = new PipedInputStream();
                PrintStream requests =
                        new PrintStream(new PipedOutputStream(in), true, StandardCharsets.UTF_8)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread server =
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            new McpTransport(new McpDispatcher(registry))
                                                    .start(in, out));
            try {
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"id\":41,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":41}}");
                assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                requests.println("{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"ping\"}");
                await().atMost(TIMEOUT)
                        .until(() -> out.toString(StandardCharsets.UTF_8).contains("\"id\":42"));
            } finally {
                release.countDown();
                requests.close();
                server.join(5000);
            }
            assertThat(server.isAlive()).isFalse();
            assertThat(out.toString(StandardCharsets.UTF_8))
                    .contains("\"id\":42")
                    .doesNotContain("\"id\":41");
        }
    }

    @Test
    void aResponseAlreadyBeingWrittenWinsAgainstCancellation() throws Exception {
        try (ToolRegistry registry = new ToolRegistry();
                PipedInputStream in = new PipedInputStream();
                PrintStream requests =
                        new PrintStream(new PipedOutputStream(in), true, StandardCharsets.UTF_8)) {
            BlockingOutput out = new BlockingOutput();
            Thread server =
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            new McpTransport(new McpDispatcher(registry))
                                                    .start(in, out));
            String ping = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";
            try {
                requests.println(ping);
                assertThat(out.entered.await(5, TimeUnit.SECONDS)).isTrue();
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
                out.release.countDown();
                await().atMost(TIMEOUT).until(() -> out.contents().lines().count() == 1);
                requests.println(ping);
                await().atMost(TIMEOUT).until(() -> out.contents().lines().count() == 2);
            } finally {
                out.release.countDown();
                requests.close();
                server.join(5000);
            }
            assertThat(server.isAlive()).isFalse();
            assertThat(out.contents().lines()).allMatch(line -> line.contains("\"id\":1"));
        }
    }

    @Test
    void blockedOutputDoesNotPreventCancellationOfAnotherRequest() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ToolRegistry registry =
                        new ToolRegistry() {
                            @Override
                            public Map<String, Object> execute(
                                    String name, Map<String, Object> args) {
                                started.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    interrupted.countDown();
                                }
                                return Map.of();
                            }
                        };
                PipedInputStream in = new PipedInputStream();
                PrintStream requests =
                        new PrintStream(new PipedOutputStream(in), true, StandardCharsets.UTF_8)) {
            BlockingOutput out = new BlockingOutput();
            Thread server =
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            new McpTransport(new McpDispatcher(registry))
                                                    .start(in, out));
            try {
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\"}}");
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                requests.println("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
                assertThat(out.entered.await(5, TimeUnit.SECONDS)).isTrue();
                requests.println(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
                assertThat(interrupted.await(2, TimeUnit.SECONDS))
                        .as("cancel the unrelated request while output is blocked")
                        .isTrue();
            } finally {
                release.countDown();
                out.release.countDown();
                requests.close();
                server.join(5000);
            }
            assertThat(server.isAlive()).isFalse();
            assertThat(out.contents()).contains("\"id\":2").doesNotContain("\"id\":1");
        }
    }

    private static String runQueued(String input) throws Exception {
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.submit(
                () -> {
                    occupied.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ToolRegistry registry = new ToolRegistry()) {
            try {
                assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(
                                new McpTransport(new McpDispatcher(registry), executor)
                                        .start(
                                                new ByteArrayInputStream(
                                                        input.getBytes(StandardCharsets.UTF_8)),
                                                out))
                        .isZero();
            } finally {
                release.countDown();
                executor.shutdown();
                assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            executor.shutdownNow();
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static final class BlockingOutput extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final AtomicBoolean first = new AtomicBoolean(true);
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void write(int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            if (first.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("timed out waiting to release output");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            bytes.write(data, offset, length);
        }

        private String contents() {
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
