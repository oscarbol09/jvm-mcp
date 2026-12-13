package dev.jvmmcp;

import dev.jvmmcp.core.attach.AttachResult;
import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.jmx.JmxConnectionManager;
import dev.jvmmcp.core.model.SpringBeanDetail;
import dev.jvmmcp.core.model.SpringBeansReport;
import dev.jvmmcp.core.model.SpringContextBeans;
import dev.jvmmcp.core.spring.ActuatorAuth;
import dev.jvmmcp.core.spring.ActuatorProbe;
import dev.jvmmcp.core.spring.SpringBeansClient;
import dev.jvmmcp.core.spring.SpringBeansParser;
import dev.jvmmcp.core.util.SimpleJson;
import java.util.Optional;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

@Command(
        name = "beans",
        aliases = {"bean", "spring-beans", "sb"},
        description =
                "Inspects live Spring Boot ApplicationContext beans, scopes, types, and dependency graphs",
        mixinStandardHelpOptions = true)
public class BeansCommand implements Callable<Integer> {

    @Parameters(
            index = "0",
            defaultValue = "0",
            description = "Target JVM Process ID (PID). Omit if using --actuator.")
    long pid;

    @Option(
            names = {"--filter", "-f"},
            description =
                    "Filter beans by name or type using glob patterns (e.g. '*Service*', '*Repository*')")
    String filter;

    @Option(
            names = {"--detail", "-d"},
            description =
                    "Show bean details; exact name or alias is preferred, with case-insensitive fallback only when unambiguous")
    String detailBeanName;

    @Option(
            names = {"--actuator", "-a"},
            description = "Direct Actuator Base URL (e.g. 'http://localhost:8080')")
    String actuatorUrl;

    @Option(names = "--actuator-user", description = "Username for Actuator Basic authentication")
    String actuatorUser;

    @Option(
            names = "--actuator-password",
            description = "Password for Actuator Basic authentication")
    String actuatorPassword;

    @Option(
            names = "--actuator-token",
            description = "Bearer token sent as 'Authorization: Bearer <token>'")
    String actuatorToken;

    @Option(
            names = {"--insecure", "-k"},
            description =
                    "Trust any TLS certificate (for self-signed HTTPS endpoints). Not recommended for production.")
    boolean insecure;

    @Option(
            names = {"--json"},
            description = "Output in JSON format")
    boolean json;

    private final JvmAttachService attachService;
    private final java.util.function.Function<String, String> envProvider;

    public BeansCommand() {
        this(new JvmAttachService(), System::getenv);
    }

    public BeansCommand(JvmAttachService attachService) {
        this(attachService, System::getenv);
    }

    public BeansCommand(
            JvmAttachService attachService,
            java.util.function.Function<String, String> envProvider) {
        this.attachService = attachService;
        this.envProvider = envProvider != null ? envProvider : System::getenv;
    }

    @Override
    public Integer call() {
        // Explicit CLI credentials pick the auth mode, so ACTUATOR_* variables for the
        // other mode are ignored (same precedence as ActuatorCommand). Environment
        // variables only fill in the half of a username/password pair not passed on the
        // command line, or supply everything when no credential flag is given.
        boolean cliBasic = actuatorUser != null || actuatorPassword != null;
        String effectiveToken = actuatorToken;
        String effectiveUser = actuatorUser;
        String effectivePassword = actuatorPassword;
        if (cliBasic) {
            if (effectiveUser == null) {
                effectiveUser = envProvider.apply("ACTUATOR_USER");
            }
            if (effectivePassword == null) {
                effectivePassword = envProvider.apply("ACTUATOR_PASSWORD");
            }
        } else if (actuatorToken == null) {
            effectiveToken = envProvider.apply("ACTUATOR_TOKEN");
            effectiveUser = envProvider.apply("ACTUATOR_USER");
            effectivePassword = envProvider.apply("ACTUATOR_PASSWORD");
        }

        ActuatorAuth auth =
                new ActuatorAuth(effectiveUser, effectivePassword, effectiveToken, insecure);
        Optional<String> authError = auth.validate();
        if (authError.isPresent()) {
            System.err.println("[jvm-mcp] Error: " + authError.get());
            return 1;
        }
        if (insecure) {
            System.err.println(
                    "[jvm-mcp] Warning: --insecure disables TLS certificate and hostname verification.");
        }
        if (auth.hasCredentials()
                && actuatorUrl != null
                && actuatorUrl.trim().toLowerCase().startsWith("http://")) {
            System.err.println(
                    "[jvm-mcp] Warning: credentials are sent over plain HTTP. Use an https:// URL where possible.");
        }

        SpringBeansClient client =
                new SpringBeansClient(new ActuatorProbe(auth), new SpringBeansParser());
        SpringBeansReport report;

        if (actuatorUrl != null && !actuatorUrl.isBlank()) {
            try {
                report = client.inspectFromActuatorUrl(pid, actuatorUrl, filter);
            } catch (IllegalArgumentException e) {
                System.err.println("[jvm-mcp] Error: " + e.getMessage());
                return 1;
            }
        } else {
            if (pid <= 0) {
                System.err.println(
                        "[jvm-mcp] Error: Specify a valid target PID or pass --actuator <url>");
                return 1;
            }

            try {
                AttachResult attachResult = attachService.attach(String.valueOf(pid));

                if (!attachResult.isSuccessful()) {
                    System.err.println("[jvm-mcp] " + attachResult.message());
                    return 1;
                }

                com.sun.tools.attach.VirtualMachine vm = attachResult.virtualMachine().orElse(null);
                boolean[] jmxManagerOwnsVm = {false};
                try {
                    report =
                            client.inspectBeansWithJmxProvider(
                                    pid,
                                    vm,
                                    () -> {
                                        JmxConnectionManager manager =
                                                vm != null
                                                        ? JmxConnectionManager.connect(vm, pid)
                                                        : JmxConnectionManager.connectLocal();
                                        jmxManagerOwnsVm[0] = true;
                                        return manager;
                                    },
                                    filter);
                } finally {
                    if (vm != null && !jmxManagerOwnsVm[0]) {
                        attachService.detach(vm);
                    }
                }
            } catch (LinkageError e) {
                return AttachApiErrors.reportUnavailable(e);
            } catch (Exception e) {
                System.err.println("[jvm-mcp] Error inspecting Spring beans: " + e.getMessage());
                return 1;
            }
        }

        if (report != null
                && report.discoverySource() != null
                && (report.discoverySource().startsWith("NOT_AVAILABLE")
                        || report.discoverySource().startsWith("ACTUATOR_UNREACHABLE"))) {
            System.err.println(
                    "[jvm-mcp] Error: Unable to inspect Spring beans: " + report.discoverySource());
            System.err.println(
                    "[jvm-mcp] Hint: Configure the Actuator beans endpoint through your approved management configuration "
                            + "or enable Spring JMX with spring.jmx.enabled=true.");
            return 1;
        }

        if (json) {
            if (detailBeanName != null && !detailBeanName.isBlank()) {
                try {
                    Optional<SpringBeansClient.BeanDetailMatch> detailOpt =
                            client.getBeanDetailMatch(report, detailBeanName);
                    if (detailOpt.isEmpty()) {
                        System.err.printf(
                                "[jvm-mcp] Bean '%s' not found in active contexts.%n",
                                detailBeanName);
                        return 1;
                    }
                    System.out.println(SimpleJson.toJson(detailOpt.get()));
                    return 0;
                } catch (SpringBeansClient.AmbiguousBeanMatchException e) {
                    System.err.println("[jvm-mcp] Error: " + e.getMessage());
                    return 1;
                }
            }
            System.out.println(SimpleJson.toJson(report));
            return 0;
        }

        if (detailBeanName != null && !detailBeanName.isBlank()) {
            return printBeanDetail(client, report, detailBeanName);
        } else {
            printBeansOverview(report);
            return 0;
        }
    }

    private void printBeansOverview(SpringBeansReport report) {
        System.out.println("=".repeat(90));
        System.out.printf(
                " SPRING BEANS INSPECTION (PID: %d, Source: %s)%n",
                report.pid(), report.discoverySource());
        System.out.println("=".repeat(90));
        System.out.printf("Total Beans Matched: %d%n", report.totalBeans());

        if (report.totalBeans() == 0) {
            System.out.println(
                    "No beans matched the specified criteria or context is not accessible.");
            return;
        }

        for (SpringContextBeans context : report.contexts()) {
            System.out.println("-".repeat(90));
            System.out.printf(
                    "CONTEXT: %s (Parent: %s, Count: %d)%n",
                    context.contextId(),
                    context.parentId() != null ? context.parentId() : "none",
                    context.beanCount());
            System.out.println("-".repeat(90));
            System.out.printf(
                    "%-32s %-12s %-32s %s%n", "BEAN NAME", "SCOPE", "TYPE", "DEPENDENCIES");
            System.out.println("-".repeat(90));

            for (SpringBeanDetail bean : context.beans()) {
                String typeShort = bean.type() != null ? bean.type() : "unknown";
                if (typeShort.length() > 30) {
                    typeShort = typeShort.substring(typeShort.lastIndexOf('.') + 1);
                }
                String depsCount = bean.dependencies().size() + " direct";

                System.out.printf(
                        "%-32s %-12s %-32s %s%n",
                        truncate(bean.name(), 30),
                        bean.scope(),
                        truncate(typeShort, 30),
                        depsCount);
            }
        }
    }

    private int printBeanDetail(
            SpringBeansClient client, SpringBeansReport report, String beanName) {
        final SpringBeansClient.BeanDetailMatch match;
        try {
            Optional<SpringBeansClient.BeanDetailMatch> detailOpt =
                    client.getBeanDetailMatch(report, beanName);
            if (detailOpt.isEmpty()) {
                System.err.printf("[jvm-mcp] Bean '%s' not found in active contexts.%n", beanName);
                return 1;
            }
            match = detailOpt.get();
        } catch (SpringBeansClient.AmbiguousBeanMatchException e) {
            System.err.println("[jvm-mcp] Error: " + e.getMessage());
            return 1;
        }

        SpringBeanDetail bean = match.bean();
        System.out.println("=".repeat(80));
        System.out.printf(" BEAN DETAIL: %s%n", bean.name());
        System.out.println("=".repeat(80));
        System.out.printf(
                "Context     : %s%n", match.contextId() != null ? match.contextId() : "unknown");
        System.out.printf("Match       : %s%n", formatMatchMode(match.matchedBy()));
        System.out.printf("Type        : %s%n", bean.type());
        System.out.printf("Scope       : %s%n", bean.scope());
        System.out.printf(
                "Aliases     : %s%n",
                bean.aliases() == null || bean.aliases().isEmpty()
                        ? "none"
                        : String.join(", ", bean.aliases()));
        System.out.printf(
                "Resource    : %s%n", bean.resource() != null ? bean.resource() : "unknown");
        System.out.println("-".repeat(80));
        System.out.printf("DIRECT DEPENDENCIES (%d)%n", bean.dependencies().size());
        if (bean.dependencies().isEmpty()) {
            System.out.println("  (None)");
        } else {
            for (String dep : bean.dependencies()) {
                System.out.println("  -> " + dep);
            }
        }
        return 0;
    }

    private String formatMatchMode(String matchedBy) {
        if ("CASE_INSENSITIVE_FALLBACK".equals(matchedBy)) {
            return "case-insensitive fallback";
        }
        return "exact";
    }

    private String truncate(String text, int max) {
        if (text == null) return "unknown";
        if (text.length() <= max) return text;
        return text.substring(0, max - 3) + "...";
    }
}
