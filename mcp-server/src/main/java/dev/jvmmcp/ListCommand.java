package dev.jvmmcp;

import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.model.JvmProcess;
import dev.jvmmcp.core.util.SimpleJson;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(
        name = "list",
        aliases = {"ps", "ls"},
        description = "Lists all running Java Virtual Machines on the host",
        mixinStandardHelpOptions = true)
public class ListCommand implements Callable<Integer> {

    @Option(
            names = {"--json"},
            description = "Output in JSON format")
    boolean json;

    private final JvmAttachService service;

    @Option(names = "--attachable", description = "List only attachable JVM processes")
    private boolean attachableOnly;

    public ListCommand() {
        this.service = new JvmAttachService();
    }

    public ListCommand(JvmAttachService service) {
        this.service = service;
    }

    @Override
    public Integer call() {
        List<JvmProcess> jvms;
        try {
            jvms = service.listJvms();
        } catch (LinkageError e) {
            return AttachApiErrors.reportUnavailable(e);
        } catch (Exception e) {
            System.err.println("[jvm-mcp] Error listing JVM processes: " + e.getMessage());
            return 1;
        }

        if (attachableOnly) {
            jvms = jvms.stream().filter(JvmProcess::isAttachable).toList();
        }

        if (json) {
            System.out.println(SimpleJson.toJson(jvms));
            return 0;
        }

        if (jvms.isEmpty()) {
            System.out.println("No running JVM processes discovered.");
            return 0;
        }

        String header =
                String.format(
                        "%-10s %-14s %-16s %-30s %-30s %-10s",
                        "PID",
                        "JAVA VERSION",
                        "FRAMEWORK",
                        "MAIN CLASS",
                        "DISPLAY NAME",
                        "ATTACHABLE");
        System.out.println(header);
        System.out.println("-".repeat(header.length()));

        for (JvmProcess jvm : jvms) {
            String mainClass = jvm.mainClass();
            if (mainClass.length() > 28) {
                mainClass = mainClass.substring(0, 25) + "...";
            }

            String displayName = jvm.displayName();
            if (displayName.length() > 28) {
                displayName = displayName.substring(0, 25) + "...";
            }

            String javaVersion = jvm.javaVersion() != null ? jvm.javaVersion() : "N/A";
            System.out.printf(
                    "%-10d %-14s %-16s %-30s %-30s %-10s%n",
                    jvm.pid(),
                    javaVersion,
                    jvm.framework().getDisplayName(),
                    mainClass,
                    displayName,
                    jvm.isAttachable());
        }

        return 0;
    }
}
