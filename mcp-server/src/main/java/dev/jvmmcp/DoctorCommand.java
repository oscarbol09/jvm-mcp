package dev.jvmmcp;

import dev.jvmmcp.core.attach.JvmAttachService;
import java.util.Locale;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;

@Command(
        name = "doctor",
        mixinStandardHelpOptions = true,
        description = "Check environment readiness for JVM-MCP")
public class DoctorCommand implements Callable<Integer> {

    private static final System.Logger LOG = System.getLogger(DoctorCommand.class.getName());

    private final JvmAttachService attachService;

    public DoctorCommand() {
        this(new JvmAttachService());
    }

    public DoctorCommand(JvmAttachService attachService) {
        this.attachService = attachService;
    }

    @Override
    public Integer call() {
        System.out.println("JVM-MCP Doctor");
        System.out.println("--------------");
        System.out.println("OS Name:       " + System.getProperty("os.name"));
        System.out.println("OS Arch:       " + System.getProperty("os.arch"));
        System.out.println("OS Version:    " + System.getProperty("os.version"));
        System.out.println("Java Version:  " + System.getProperty("java.version"));
        System.out.println("Java Vendor:   " + System.getProperty("java.vendor"));
        System.out.println("Java Home:     " + System.getProperty("java.home"));
        System.out.println("User Name:     " + System.getProperty("user.name"));
        System.out.println();

        System.out.println("Checking JVM Runtime Compatibility...");
        boolean javaVersionOk = checkJavaVersion(Runtime.version(), System.out);
        checkJvmVendor(
                System.getProperty("java.vendor", ""),
                System.getProperty("java.vm.name", ""),
                System.out);
        checkContainerEnvironment(System.out);

        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String osArch = System.getProperty("os.arch", "");
        if (osName.contains("linux")) {
            checkLinuxPtraceScope(System.out);
        } else if (osName.contains("mac") || osName.contains("darwin")) {
            if (osArch.equalsIgnoreCase("x86_64")) {
                checkMacRosettaTranslation(osArch, isRunningUnderRosetta(), System.out);
            }
        }
        System.out.println();

        System.out.println("Checking Attach API Capabilities...");
        try {
            var jvms = attachService.listJvms();
            System.out.println("[OK] Attach API is functioning.");
            System.out.println(
                    "[OK] Found "
                            + jvms.size()
                            + " local Java processes accessible to user '"
                            + System.getProperty("user.name")
                            + "'.");

            if (jvms.isEmpty()) {
                System.out.println(
                        "\nNote: No Java processes found. Ensure your target applications are running as the same OS user.");
            }
        } catch (LinkageError e) {
            // NoClassDefFoundError (com/sun/tools/attach/VirtualMachine) is an Error, not an
            // Exception, so it escapes a bare catch(Exception) and crashes doctor with a stack
            // trace. It surfaces when the jdk.attach module is absent, e.g. running on a JRE.
            System.out.println(
                    "[ERROR] JVM Attach API unavailable (jdk.attach module missing): "
                            + e.getMessage());
            System.out.println(
                    "    Resolution: Run jvm-mcp on a full JDK (Java Development Kit), not a bare JRE.");
            return 1;
        } catch (Exception e) {
            System.out.println("[ERROR] Attach API failed to initialize: " + e.getMessage());
            System.out.println(
                    "    Resolution: Ensure you are running this CLI as the same user as the target JVM.");
            return 1;
        }

        if (!javaVersionOk) {
            return 1;
        }

        System.out.println();
        System.out.println("Your system is ready to use JVM-MCP.");
        return 0;
    }

    static boolean checkJavaVersion(Runtime.Version version, java.io.PrintStream out) {
        int feature = version.feature();
        if (feature < 21) {
            out.println(
                    "[ERROR] Java 21 or higher is required (current: "
                            + feature
                            + "). Virtual threads and standard features require JDK 21+.");
            return false;
        }
        out.println("[OK] Java version " + feature + " meets the minimum requirement (Java 21+).");
        return true;
    }

    static void checkJvmVendor(String vendor, String vmName, java.io.PrintStream out) {
        String combined =
                ((vendor != null ? vendor : "") + " " + (vmName != null ? vmName : ""))
                        .toLowerCase(Locale.ROOT);
        if (combined.contains("openj9")
                || combined.contains("semeru")
                || combined.contains("ibm")) {
            out.println(
                    "[!] Detected OpenJ9 / IBM JVM. HotSpot Attach API (jdk.attach) has limited compatibility. Use Actuator HTTP mode if local attach fails.");
        } else {
            out.println(
                    "[OK] HotSpot-compatible JVM detected ("
                            + (vendor != null && !vendor.isBlank() ? vendor : "Standard")
                            + "). Dynamic Attach API fully supported.");
        }
    }

    static void checkContainerEnvironment(java.io.PrintStream out) {
        checkContainerEnvironment(
                java.nio.file.Path.of("/.dockerenv"),
                java.nio.file.Path.of("/run/.containerenv"),
                out);
    }

    static void checkContainerEnvironment(
            java.nio.file.Path dockerenv,
            java.nio.file.Path containerenv,
            java.io.PrintStream out) {
        if (java.nio.file.Files.exists(dockerenv) || java.nio.file.Files.exists(containerenv)) {
            out.println(
                    "[!] Container environment detected. JVM Attach API requires sharing the host PID namespace (--pid=host) or executing within the same container namespace.");
        }
    }

    static void checkLinuxPtraceScope(java.io.PrintStream out) {
        checkLinuxPtraceScope(java.nio.file.Path.of("/proc/sys/kernel/yama/ptrace_scope"), out);
    }

    static void checkLinuxPtraceScope(java.nio.file.Path ptracePath, java.io.PrintStream out) {
        if (java.nio.file.Files.exists(ptracePath)) {
            try {
                String val = java.nio.file.Files.readString(ptracePath).trim();
                if ("0".equals(val)) {
                    out.println(
                            "[OK] Linux yama/ptrace_scope is 0 (classic ptrace permissions; unrestricted same-user attach).");
                } else {
                    out.println(
                            "[!] Linux yama/ptrace_scope is set to "
                                    + val
                                    + ". Non-child attach requires target JVM to allow ptrace or matching UID/CAP_SYS_PTRACE capability.");
                }
            } catch (Exception e) {
                // Ignore if permission denied reading procfs
                LOG.log(
                        System.Logger.Level.DEBUG,
                        "Failed to read ptrace_scope from " + ptracePath,
                        e);
            }
        }
    }

    static void checkMacRosettaTranslation(
            String osArch, boolean runningUnderRosetta, java.io.PrintStream out) {
        if (osArch == null || !osArch.equalsIgnoreCase("x86_64") || !runningUnderRosetta) {
            return;
        }
        out.println(
                "[!] Running an x86_64 JVM under Rosetta 2 translation on macOS."
                        + " Cross-architecture Attach API cannot inspect native ARM64 Java processes."
                        + " Resolution: Install and use a native aarch64 JDK for full compatibility.");
    }

    private static boolean isRunningUnderRosetta() {
        try {
            Process process =
                    new ProcessBuilder("sysctl", "-n", "sysctl.proc_translated")
                            .redirectErrorStream(true)
                            .start();
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0
                    && "1".equals(new String(process.getInputStream().readAllBytes()).trim());
        } catch (Exception e) {
            // The sysctl key is unavailable on Intel Macs and other non-Rosetta systems.
            LOG.log(System.Logger.Level.DEBUG, "Failed to check Rosetta translation via sysctl", e);
            return false;
        }
    }
}
