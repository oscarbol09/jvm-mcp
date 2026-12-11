package dev.jvmmcp;

import dev.jvmmcp.core.attach.AttachResult;
import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.pg.PostgresSchemaReader;
import dev.jvmmcp.core.spring.ActuatorClient;
import dev.jvmmcp.server.protocol.McpDispatcher;
import dev.jvmmcp.server.tool.ActuatorToolHandler;
import dev.jvmmcp.server.tool.JvmDiagnosticToolHandler;
import dev.jvmmcp.server.tool.PostgresToolHandler;
import dev.jvmmcp.server.tool.SpringBeansToolHandler;
import dev.jvmmcp.server.tool.ToolRegistry;
import dev.jvmmcp.server.transport.McpTransport;
import java.io.InputStream;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(name = "serve", description = "Starts the JVM-MCP server", mixinStandardHelpOptions = true)
public class ServeCommand implements Callable<Integer> {

    @Option(
            names = "--transport",
            defaultValue = "stdio",
            description = "Transport protocol: stdio (planned/experimental: sse)")
    String transport;

    @Option(
            names = "--spring",
            hidden = true,
            description = "Experimental Spring AI layer (planned)")
    boolean useSpring;

    @Option(names = "--attach", description = "Target PID to attach explicitly before serving")
    Integer targetPid;

    @Option(
            names = "--restrict-pid",
            description = "Restrict PID-based tools exclusively to the PID configured via --attach")
    boolean restrictPid;

    @Option(
            names = "--actuator",
            description = "Target Actuator Base URL (e.g. http://localhost:8080)")
    String actuatorUrl;

    @Option(
            names = "--pg",
            description = "Target PostgreSQL JDBC URL (e.g. jdbc:postgresql://localhost:5432/mydb)")
    String pgUrl;

    private final JvmAttachService attachService;
    private final InputStream inStream;
    static InputStream testInStream = null;

    public ServeCommand() {
        this(new JvmAttachService(), null);
    }

    public ServeCommand(JvmAttachService attachService) {
        this(attachService, null);
    }

    public ServeCommand(JvmAttachService attachService, InputStream inStream) {
        this.attachService = attachService;
        this.inStream = inStream;
    }

    @Override
    public Integer call() {
        if (!"stdio".equalsIgnoreCase(transport) && !"sse".equalsIgnoreCase(transport)) {
            System.err.println(
                    "[jvm-mcp] Unsupported transport '"
                            + transport
                            + "'. Supported values: stdio, sse.");
            new CommandLine(this).usage(System.err);
            return CommandLine.ExitCode.USAGE;
        }

        if (restrictPid && targetPid == null) {
            System.err.println("[jvm-mcp] --restrict-pid requires --attach <PID> to be specified.");
            new CommandLine(this).usage(System.err);
            return CommandLine.ExitCode.USAGE;
        }

        if ("sse".equalsIgnoreCase(transport) || useSpring) {
            System.err.println(
                    "[jvm-mcp] Spring layer not yet implemented. Please use stdio transport.");
            return 1;
        }

        if (targetPid != null) {
            AttachResult result;
            try {
                result = attachService.attach(String.valueOf(targetPid));
            } catch (LinkageError e) {
                return AttachApiErrors.reportUnavailable(e);
            }

            if (!result.isSuccessful()) {
                System.err.println(
                        "[jvm-mcp] Error attaching to target PID "
                                + targetPid
                                + ": "
                                + result.message());
                return 1;
            }

            result.virtualMachine().ifPresent(attachService::detach);

            System.err.println("[jvm-mcp] Successfully attached to target PID " + targetPid);
        }

        System.err.println("[jvm-mcp] Starting server via transport: " + transport + "...");

        try (ToolRegistry registry = new ToolRegistry()) {
            registry.register(
                    JvmDiagnosticToolHandler.withDefaultPid(attachService, targetPid, restrictPid));
            registry.register(
                    new PostgresToolHandler(
                            PostgresSchemaReader::new, System::getenv, pgUrl, true));
            registry.register(
                    new ActuatorToolHandler(
                            ActuatorClient::new, System::getenv, actuatorUrl, true));
            registry.register(
                    SpringBeansToolHandler.withDefaultPid(attachService, targetPid, restrictPid));

            InputStream in =
                    inStream != null ? inStream : (testInStream != null ? testInStream : System.in);

            return new McpTransport(new McpDispatcher(registry)).start(in, System.out);
        }
    }
}
