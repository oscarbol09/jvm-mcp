package dev.jvmmcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import dev.jvmmcp.core.attach.AttachResult;
import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.model.Framework;
import dev.jvmmcp.core.model.JvmProcess;
import dev.jvmmcp.core.util.SimpleJson;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import picocli.CommandLine;

@ExtendWith(MockitoExtension.class)
class ServeCommandTest {

    @Mock private JvmAttachService mockAttachService;

    @Test
    @DisplayName("serve command with --help should display options and return exit code 0")
    void shouldDisplayHelp() {
        CommandLine cmd = new CommandLine(new JvmMcp());
        int exitCode = cmd.execute("serve", "--help");

        assertThat(exitCode).isZero();
    }

    @Test
    @DisplayName("serve command with unimplemented sse transport should return exit code 1")
    void shouldFailOnUnimplementedSseTransport() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            CommandLine cmd = new CommandLine(new JvmMcp());
            int exitCode = cmd.execute("serve", "--transport", "sse");

            assertThat(exitCode).isEqualTo(1);
            assertThat(err.toString()).contains("Spring layer not yet implemented");
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("serve command should reject unknown transport before attach or startup")
    void shouldRejectUnknownTransportBeforeStartup() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        java.io.InputStream unreadableInput =
                new java.io.InputStream() {
                    @Override
                    public int read() {
                        throw new AssertionError(
                                "input should not be read for an invalid transport");
                    }
                };
        ServeCommand command = new ServeCommand(mockAttachService, unreadableInput);
        command.targetPid = 42L;

        try {
            System.setErr(new PrintStream(err));
            int exitCode = new CommandLine(command).execute("--transport", "websocket");

            assertThat(exitCode).isEqualTo(2);
            assertThat(err.toString()).contains("Unsupported transport");
            assertThat(err.toString()).contains("Usage:");
            assertThat(err.toString()).doesNotContain("Starting server");
            verifyNoInteractions(mockAttachService);
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("serve command with --spring option should return exit code 1")
    void shouldFailOnSpringOption() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            CommandLine cmd = new CommandLine(new JvmMcp());
            int exitCode = cmd.execute("serve", "--spring");

            assertThat(exitCode).isEqualTo(1);
            assertThat(err.toString()).contains("Spring layer not yet implemented");
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("serve command with stdio transport should return exit code 0")
    void shouldAcceptStdioTransport() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setErr(new PrintStream(err));
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            CommandLine cmd = new CommandLine(new JvmMcp());
            int exitCode = cmd.execute("serve", "--transport", "StDiO");

            assertThat(exitCode).isZero();
            assertThat(err.toString()).contains("Starting server via transport: StDiO");
        } finally {
            System.setErr(originalErr);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("serve command with valid --attach PID should attach and return 0")
    void shouldAttachToValidPid() {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ServeCommand command = new ServeCommand(mockAttachService);
        command.targetPid = targetPid;
        command.transport = "stdio";

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setErr(new PrintStream(err));
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            assertThat(err.toString()).contains("Successfully attached to target PID " + targetPid);
            assertThat(err.toString()).contains("Starting server via transport: stdio");
        } finally {
            System.setErr(originalErr);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("serve command with non-existent --attach PID should return exit code 1")
    void shouldFailOnNonExistentAttachPid() {
        long targetPid = 999999999L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.processNotFound(String.valueOf(targetPid)));

        ServeCommand command = new ServeCommand(mockAttachService);
        command.targetPid = targetPid;
        command.transport = "stdio";

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            Integer exitCode = command.call();

            assertThat(exitCode).isEqualTo(1);
            assertThat(err.toString()).contains("Error attaching to target PID " + targetPid);
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("Direct invocation of ServeCommand should return exit code 0")
    void shouldCallDirectly() {
        ServeCommand command = new ServeCommand();
        command.transport = "stdio";

        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Integer exitCode = command.call();
            assertThat(exitCode).isZero();
        } finally {
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("initialize MCP handshake returns a valid protocolVersion")
    void shouldInitializeHandshake() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\", \"params\": {\"protocolVersion\": \"2024-11-05\"}}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            assertThat(response.get("jsonrpc")).isEqualTo("2.0");
            assertThat(response.get("id")).isEqualTo(1);
            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result).isNotNull();
            assertThat(result.get("protocolVersion")).isEqualTo("2024-11-05");
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("stray System.out output while serving goes to stderr, not the protocol stream")
    void shouldKeepStrayStdoutOutOfProtocolStream() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream protocolOut = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(protocolOut);
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            byte[] request =
                    "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\"}\n"
                            .getBytes(StandardCharsets.UTF_8);
            // A third-party library printing to stdout while the server reads its input.
            ServeCommand.testInStream =
                    new java.io.InputStream() {
                        private final java.io.ByteArrayInputStream delegate =
                                new java.io.ByteArrayInputStream(request);
                        private boolean printed;

                        @Override
                        public int read() {
                            strayPrint();
                            return delegate.read();
                        }

                        @Override
                        public int read(byte[] b, int off, int len) {
                            strayPrint();
                            return delegate.read(b, off, len);
                        }

                        private void strayPrint() {
                            if (!printed) {
                                printed = true;
                                System.out.println("STRAY-DIAGNOSTIC-LINE");
                            }
                        }
                    };

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            // stdout carries only the JSON-RPC response.
            String stdout = out.toString(StandardCharsets.UTF_8);
            assertThat(stdout).doesNotContain("STRAY-DIAGNOSTIC-LINE");
            Map<String, Object> response = SimpleJson.parseObject(stdout.trim());
            assertThat(response.get("id")).isEqualTo(7);
            assertThat(response.get("result")).isNotNull();
            // The stray line went to stderr instead.
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("STRAY-DIAGNOSTIC-LINE");
            // System.out is restored once serving ends.
            assertThat(System.out).isSameAs(protocolOut);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("tools/call with unknown tool returns error")
    void shouldReturnErrorForUnknownTool() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 2, \"method\": \"tools/call\", \"params\": {\"name\": \"unknown_tool\", \"arguments\": {}}}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);

            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result).isNotNull();
            assertThat(result.get("isError")).isEqualTo(true);
            List<Map<String, Object>> content = asListOfMaps(result.get("content"));
            assertThat(content).isNotNull();
            assertThat(content.get(0).get("text").toString())
                    .contains("Unknown tool: unknown_tool");
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("tools/call with missing parameters returns error")
    void shouldReturnErrorForMissingParams() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 3, \"method\": \"tools/call\", \"params\": {\"name\": \"get_memory_summary\", \"arguments\": {}}}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);

            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result).isNotNull();
            assertThat(result.get("isError")).isEqualTo(true);
            List<Map<String, Object>> content = asListOfMaps(result.get("content"));
            assertThat(content).isNotNull();
            assertThat(content.get(0).get("text").toString())
                    .contains("Missing required argument: pid");
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("ping returns empty result")
    void shouldRespondToPing() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input = "{\"jsonrpc\": \"2.0\", \"id\": 10, \"method\": \"ping\"}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            assertThat(response.get("id")).isEqualTo(10);
            assertThat(response.get("result")).isEqualTo(Map.of());
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("notifications do not emit responses")
    void shouldHandleNotificationWithoutResponse() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input = "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();
            assertThat(out.toString().trim()).isEmpty();
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("unknown method returns -32601 Method not found")
    void shouldReturnMethodNotFound() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 11, \"method\": \"nonexistent/method\"}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            assertThat(response.get("id")).isEqualTo(11);
            Map<String, Object> error = asMap(response.get("error"));
            assertThat(error).isNotNull();
            assertThat(error.get("code")).isEqualTo(-32601);
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("list_jvms tool call invokes attach service")
    void shouldHandleListJvmsTool() throws Exception {
        when(mockAttachService.listJvms()).thenReturn(List.of());
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 12, \"method\": \"tools/call\", \"params\": {\"name\": \"list_jvms\", \"arguments\": {}}}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            assertThat(response.get("id")).isEqualTo(12);
            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result).isNotNull();
            List<Map<String, Object>> content = asListOfMaps(result.get("content"));
            assertThat(content.get(0).get("text")).isEqualTo("[]");
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("inspect_pg_schema tool with invalid URL returns error")
    void shouldHandleInvalidPgUrl() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 13, \"method\": \"tools/call\", \"params\": {\"name\": \"inspect_pg_schema\", \"arguments\": {\"url\": \"http://evil.com\"}}}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result.get("isError")).isEqualTo(true);
            List<Map<String, Object>> content = asListOfMaps(result.get("content"));
            assertThat(content.get(0).get("text").toString())
                    .contains("must start with jdbc:postgresql://");
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("tools/call with non-number pid returns error")
    void shouldHandleNonNumberPid() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 14, \"method\": \"tools/call\", \"params\": {\"name\": \"get_memory_summary\", \"arguments\": {\"pid\": \"not_a_number\"}}}\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result.get("isError")).isEqualTo(true);
            List<Map<String, Object>> content = asListOfMaps(result.get("content"));
            assertThat(content.get(0).get("text").toString()).contains("must be a number");
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @Test
    @DisplayName("invalid JSON returns -32700 Parse error")
    void shouldReturnParseErrorOnInvalidJson() throws Exception {
        ServeCommand command = new ServeCommand(mockAttachService);
        command.transport = "stdio";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = ServeCommand.testInStream;
        try {
            System.setOut(new PrintStream(out));
            String input = "{not-valid-json\n";
            ServeCommand.testInStream =
                    new java.io.ByteArrayInputStream(
                            input.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            Integer exitCode = command.call();
            assertThat(exitCode).isZero();

            String output = out.toString().trim();
            Map<String, Object> response = SimpleJson.parseObject(output);
            Map<String, Object> error = asMap(response.get("error"));
            assertThat(error).isNotNull();
            assertThat(error.get("code")).isEqualTo(-32700);
        } finally {
            System.setOut(originalOut);
            ServeCommand.testInStream = originalIn;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object obj) {
        return obj instanceof List<?> list ? (List<Map<String, Object>>) list : null;
    }

    @Test
    @DisplayName("startup validation VM is detached before server starts")
    void shouldDetachStartupVmImmediately() {
        String pid = "100";
        com.sun.tools.attach.VirtualMachine vm =
                org.mockito.Mockito.mock(com.sun.tools.attach.VirtualMachine.class);
        AtomicBoolean firstRead = new AtomicBoolean();

        when(mockAttachService.attach(pid)).thenReturn(AttachResult.success(pid, vm));

        java.io.InputStream input =
                new java.io.ByteArrayInputStream(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                    private void verifyDetached() {
                        if (firstRead.compareAndSet(false, true)) {
                            org.mockito.Mockito.verify(mockAttachService).detach(vm);
                        }
                    }

                    @Override
                    public synchronized int read(byte[] buffer, int offset, int length) {
                        verifyDetached();
                        return super.read(buffer, offset, length);
                    }

                    @Override
                    public synchronized int read() {
                        verifyDetached();
                        return super.read();
                    }
                };

        ServeCommand command = new ServeCommand(mockAttachService, input);
        command.targetPid = 100L;
        command.transport = "stdio";

        assertThat(command.call()).isZero();

        org.mockito.Mockito.verify(mockAttachService).attach(pid);
        org.mockito.Mockito.verify(mockAttachService, org.mockito.Mockito.times(1)).detach(vm);
    }

    @Test
    @DisplayName("self attachment does not detach a VirtualMachine")
    void shouldNotDetachSelfAttachment() {
        String pid = "100";

        when(mockAttachService.attach(pid)).thenReturn(AttachResult.self(pid));

        ServeCommand command =
                new ServeCommand(
                        mockAttachService,
                        new java.io.ByteArrayInputStream(
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n"
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        command.targetPid = 100L;
        command.transport = "stdio";

        assertThat(command.call()).isZero();

        org.mockito.Mockito.verify(mockAttachService).attach(pid);
        org.mockito.Mockito.verify(mockAttachService, org.mockito.Mockito.never())
                .detach(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("--actuator configures default Actuator URL for serve tools")
    void shouldUseConfiguredActuatorUrlInServeTools() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/actuator/health",
                exchange -> {
                    byte[] body = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            String input =
                    "{\"jsonrpc\": \"2.0\", \"id\": 20, \"method\": \"tools/call\", \"params\": {\"name\": \"get_actuator_health\", \"arguments\": {}}}\n";
            ServeCommand command =
                    new ServeCommand(
                            mockAttachService,
                            new java.io.ByteArrayInputStream(
                                    input.getBytes(StandardCharsets.UTF_8)));
            command.actuatorUrl = baseUrl;
            command.transport = "stdio";

            assertThat(command.call()).isZero();

            Map<String, Object> response = SimpleJson.parseObject(out.toString().trim());
            Map<String, Object> result = asMap(response.get("result"));
            assertThat(result).isNotNull();
            assertThat(result.get("isError")).isNull();
            List<Map<String, Object>> content = asListOfMaps(result.get("content"));
            assertThat(content).isNotNull();
            assertThat(content.get(0).get("text")).isEqualTo("{\"status\":\"UP\"}");
        } finally {
            System.setOut(originalOut);
            server.stop(0);
        }
    }

    @Test
    @DisplayName("serve command rejects --restrict-pid without --attach before startup")
    void shouldRejectRestrictPidWithoutAttach() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        java.io.InputStream unreadableInput =
                new java.io.InputStream() {
                    @Override
                    public int read() {
                        throw new AssertionError(
                                "input should not be read when --restrict-pid lacks --attach");
                    }
                };
        ServeCommand command = new ServeCommand(mockAttachService, unreadableInput);

        try {
            System.setErr(new PrintStream(err));
            int exitCode = new CommandLine(command).execute("--restrict-pid");

            assertThat(exitCode).isEqualTo(CommandLine.ExitCode.USAGE);
            assertThat(err.toString()).contains("--restrict-pid").contains("Usage:");
            verifyNoInteractions(mockAttachService);
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("--restrict-pid filters list_jvms and rejects other PIDs across handlers")
    void shouldEnforceRestrictPidAcrossTools() throws Exception {
        when(mockAttachService.attach("100")).thenReturn(AttachResult.success("100", null));
        when(mockAttachService.listJvms())
                .thenReturn(
                        List.of(
                                new JvmProcess(
                                        100L,
                                        "AllowedApp",
                                        "dev.jvmmcp.AllowedApp",
                                        "21",
                                        Framework.PLAIN_JAVA,
                                        true),
                                new JvmProcess(
                                        200L,
                                        "OtherApp",
                                        "dev.jvmmcp.OtherApp",
                                        "21",
                                        Framework.PLAIN_JAVA,
                                        true)));

        String input =
                String.join(
                                "\n",
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"list_jvms\",\"arguments\":{}}}",
                                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"get_memory_summary\",\"arguments\":{\"pid\":200}}}",
                                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"list_spring_beans\",\"arguments\":{\"pid\":200}}}")
                        + "\n";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            ServeCommand command =
                    new ServeCommand(
                            mockAttachService,
                            new java.io.ByteArrayInputStream(
                                    input.getBytes(StandardCharsets.UTF_8)));

            int exitCode = new CommandLine(command).execute("--attach", "100", "--restrict-pid");
            assertThat(exitCode).isZero();

            String[] lines = out.toString(StandardCharsets.UTF_8).trim().split("\\R");
            assertThat(lines).hasSize(3);

            Map<Integer, Map<String, Object>> responsesById = new java.util.HashMap<>();
            for (String line : lines) {
                Map<String, Object> frame = SimpleJson.parseObject(line);
                responsesById.put(((Number) frame.get("id")).intValue(), frame);
            }
            assertThat(responsesById).containsOnlyKeys(1, 2, 3);

            Map<String, Object> listResult = asMap(responsesById.get(1).get("result"));
            String jvmsJson = asListOfMaps(listResult.get("content")).get(0).get("text").toString();
            assertThat(jvmsJson).contains("AllowedApp").doesNotContain("OtherApp");

            Map<String, Object> memoryResult = asMap(responsesById.get(2).get("result"));
            assertThat(memoryResult.get("isError")).isEqualTo(true);
            assertThat(asListOfMaps(memoryResult.get("content")).get(0).get("text").toString())
                    .contains("Target PID 200 is not permitted; server is restricted to PID 100");

            Map<String, Object> beansResult = asMap(responsesById.get(3).get("result"));
            assertThat(beansResult.get("isError")).isEqualTo(true);
            assertThat(asListOfMaps(beansResult.get("content")).get(0).get("text").toString())
                    .contains("Target PID 200 is not permitted; server is restricted to PID 100");

            verify(mockAttachService, never()).attach("200");
        } finally {
            System.setOut(originalOut);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "",
                "   ",
                "jdbc:mysql://localhost/db",
                "jdbc:postgresql://remote:5432/db",
                "jdbc:postgresql://localhost/db?password=secret",
                "jdbc:postgresql://localhost/db?token%3Dsecret",
                "jdbc:postgresql://localhost/db?password=secret suffix",
                "jdbc:postgresql://user:secret suffix@localhost/db"
            })
    void shouldRejectInvalidPgUrlBeforeAttachOrStartup(String url) {
        ServeCommand command = new ServeCommand(mockAttachService, unreadableInput());
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            assertThat(new CommandLine(command).execute("--pg", url, "--attach", "123"))
                    .isEqualTo(1);
            assertThat(err.toString())
                    .contains("Invalid --pg URL")
                    .doesNotContain("secret", "suffix", "Starting server");
            verifyNoInteractions(mockAttachService);
        } finally {
            System.setErr(originalErr);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"jdbc:postgresql://localhost:5432/mydb", "jdbc:postgresql://127.0.0.1:1"})
    @DisplayName("--pg configures default PostgreSQL URL in serve tool definitions")
    void shouldExposeDefaultPgUrlInToolSchemasWhenConfigured(String pgUrl) throws Exception {
        String input = "{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"tools/list\"}\n";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            ServeCommand command =
                    new ServeCommand(
                            mockAttachService,
                            new java.io.ByteArrayInputStream(
                                    input.getBytes(StandardCharsets.UTF_8)));

            int exitCode = new CommandLine(command).execute("--pg", pgUrl);
            assertThat(exitCode).isZero();

            Map<String, Object> response = SimpleJson.parseObject(out.toString().trim());
            Map<String, Object> result = asMap(response.get("result"));
            List<Map<String, Object>> tools = asListOfMaps(result.get("tools"));
            assertThat(tools).isNotNull();

            List<Map<String, Object>> pgTools =
                    tools.stream()
                            .filter(
                                    tool ->
                                            List.of(
                                                            "inspect_pg_schema",
                                                            "find_missing_indexes",
                                                            "find_slow_queries")
                                                    .contains(tool.get("name")))
                            .toList();
            assertThat(pgTools).hasSize(3);
            for (Map<String, Object> tool : pgTools) {
                Map<String, Object> schema = asMap(tool.get("inputSchema"));
                Map<String, Object> properties = asMap(schema.get("properties"));
                Map<String, Object> urlProp = asMap(properties.get("url"));
                assertThat(urlProp).containsEntry("default", pgUrl);
                assertThat((List<?>) schema.get("required")).isEmpty();
            }
        } finally {
            System.setOut(originalOut);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {1L, 2147483648L, Long.MAX_VALUE})
    void shouldAcceptFullPositiveLongPidRange(long pid) {
        when(mockAttachService.attach(Long.toString(pid)))
                .thenReturn(AttachResult.self(Long.toString(pid)));
        ServeCommand command =
                new ServeCommand(mockAttachService, new java.io.ByteArrayInputStream(new byte[0]));
        assertThat(new CommandLine(command).execute("--attach", Long.toString(pid))).isZero();
        org.mockito.Mockito.verify(mockAttachService).attach(Long.toString(pid));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"0", "-1", "-9223372036854775808", "not-a-pid", "9223372036854775808"})
    void shouldRejectInvalidPidBeforeStartup(String pid) {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        ServeCommand command =
                new ServeCommand(
                        mockAttachService,
                        unreadableInput(),
                        () -> {
                            throw new AssertionError("must not create registry");
                        },
                        runtime);
        int exitCode = new CommandLine(command).execute("--attach", pid);
        assertThat(exitCode)
                .isEqualTo(pid.equals("not-a-pid") || pid.equals("9223372036854775808") ? 2 : 1);
        verifyNoInteractions(mockAttachService, runtime);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "",
                " ",
                "bad url",
                "ftp://localhost",
                "http://example.com",
                "http://localhost:65536",
                "http://127.0.0.1:2147483647",
                "http://192.168.1.1",
                "http://169.254.169.254",
                "http://user:secret@localhost",
                "http://localhost?token=secret",
                "http://localhost#secret",
                "http://user:secret@localhost/bad path"
            })
    void shouldRejectInvalidActuatorBeforeAttach(String url) {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        ServeCommand command =
                new ServeCommand(
                        mockAttachService,
                        unreadableInput(),
                        () -> {
                            throw new AssertionError("must not create registry");
                        },
                        runtime);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            assertThat(new CommandLine(command).execute("--attach", "123", "--actuator", url))
                    .isEqualTo(1);
            assertThat(err.toString())
                    .contains("Invalid --actuator URL")
                    .doesNotContain("secret", "Starting server");
            verifyNoInteractions(mockAttachService, runtime);
        } finally {
            System.setErr(originalErr);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "http://localhost:1",
                "http://localhost:65535",
                "http://127.0.0.1:1/app///",
                "https://[::1]:1/actuator",
                " HTTP://LOCALHOST:1/ "
            })
    void shouldValidateActuatorWithoutContactingEndpoint(String url) {
        ServeCommand command =
                new ServeCommand(mockAttachService, new java.io.ByteArrayInputStream(new byte[0]));
        assertThat(new CommandLine(command).execute("--actuator", url)).isZero();
        verifyNoInteractions(mockAttachService);
    }

    @Test
    void shouldRunShutdownHookAndUnregisterOnNormalExit() throws Exception {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        dev.jvmmcp.server.tool.ToolRegistry registry =
                org.mockito.Mockito.spy(new dev.jvmmcp.server.tool.ToolRegistry());
        org.mockito.ArgumentCaptor<Thread> hook = org.mockito.ArgumentCaptor.forClass(Thread.class);
        java.io.InputStream input =
                new java.io.InputStream() {
                    @Override
                    public int read() {
                        org.mockito.Mockito.verify(runtime).addShutdownHook(hook.capture());
                        hook.getValue().run();
                        org.mockito.Mockito.verify(registry).close();
                        return -1;
                    }
                };
        ServeCommand command = new ServeCommand(mockAttachService, input, () -> registry, runtime);
        assertThat(new CommandLine(command).execute()).isZero();
        org.mockito.Mockito.verify(runtime).removeShutdownHook(hook.getValue());
        org.mockito.Mockito.verify(registry, org.mockito.Mockito.times(2)).close();
    }

    @Test
    void shouldUnregisterHookAfterStartupFailure() {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        dev.jvmmcp.server.tool.ToolRegistry registry =
                org.mockito.Mockito.mock(dev.jvmmcp.server.tool.ToolRegistry.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("registration failed"))
                .when(registry)
                .register(org.mockito.ArgumentMatchers.any());
        ServeCommand command =
                new ServeCommand(mockAttachService, unreadableInput(), () -> registry, runtime);
        command.transport = "stdio";
        org.assertj.core.api.Assertions.assertThatThrownBy(command::call)
                .hasMessage("registration failed");
        org.mockito.ArgumentCaptor<Thread> hook = org.mockito.ArgumentCaptor.forClass(Thread.class);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(runtime, registry);
        order.verify(runtime).addShutdownHook(hook.capture());
        order.verify(registry).close();
        order.verify(runtime).removeShutdownHook(hook.getValue());
    }

    @Test
    void shouldCloseRegistryIfHookRegistrationFails() {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        dev.jvmmcp.server.tool.ToolRegistry registry =
                org.mockito.Mockito.mock(dev.jvmmcp.server.tool.ToolRegistry.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("shutdown started"))
                .when(runtime)
                .addShutdownHook(org.mockito.ArgumentMatchers.any());
        ServeCommand command =
                new ServeCommand(mockAttachService, unreadableInput(), () -> registry, runtime);
        command.transport = "stdio";
        org.assertj.core.api.Assertions.assertThatThrownBy(command::call)
                .hasMessage("shutdown started");
        org.mockito.Mockito.verify(registry).close();
        org.mockito.Mockito.verify(runtime, org.mockito.Mockito.never())
                .removeShutdownHook(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void shouldCloseRegistryWhenShutdownHasAlreadyStarted() {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        dev.jvmmcp.server.tool.ToolRegistry registry =
                org.mockito.Mockito.spy(new dev.jvmmcp.server.tool.ToolRegistry());
        org.mockito.Mockito.doThrow(new IllegalStateException("shutdown started"))
                .when(runtime)
                .removeShutdownHook(org.mockito.ArgumentMatchers.any());
        ServeCommand command =
                new ServeCommand(
                        mockAttachService,
                        new java.io.ByteArrayInputStream(new byte[0]),
                        () -> registry,
                        runtime);
        assertThat(new CommandLine(command).execute()).isZero();
        org.mockito.Mockito.verify(registry).close();
    }

    @Test
    void shouldRemoveHookAfterTransportFailure() {
        Runtime runtime = org.mockito.Mockito.mock(Runtime.class);
        dev.jvmmcp.server.tool.ToolRegistry registry =
                org.mockito.Mockito.spy(new dev.jvmmcp.server.tool.ToolRegistry());
        java.io.InputStream input =
                new java.io.InputStream() {
                    @Override
                    public int read() throws java.io.IOException {
                        throw new java.io.IOException("input failed");
                    }
                };
        ServeCommand command = new ServeCommand(mockAttachService, input, () -> registry, runtime);
        assertThat(new CommandLine(command).execute()).isEqualTo(1);
        org.mockito.Mockito.verify(runtime).removeShutdownHook(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(registry).close();
    }

    @Test
    @DisplayName("serve command reports a missing jdk.attach module instead of crashing")
    void shouldReportMissingAttachModule() {
        when(mockAttachService.attach("4242"))
                .thenThrow(new NoClassDefFoundError("com/sun/tools/attach/VirtualMachine"));
        ServeCommand command = new ServeCommand(mockAttachService);
        command.targetPid = 4242L;
        command.transport = "stdio";

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            Integer exitCode = command.call();

            assertThat(exitCode).isEqualTo(1);
            assertThat(err.toString())
                    .contains("JVM Attach API unavailable (jdk.attach module missing)")
                    .contains("com/sun/tools/attach/VirtualMachine");
        } finally {
            System.setErr(originalErr);
        }
    }

    private static java.io.InputStream unreadableInput() {
        return new java.io.InputStream() {
            @Override
            public int read() {
                throw new AssertionError("must not read input");
            }
        };
    }
}
