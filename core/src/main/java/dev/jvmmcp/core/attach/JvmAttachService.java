package dev.jvmmcp.core.attach;

import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;
import dev.jvmmcp.core.model.Framework;
import dev.jvmmcp.core.model.JvmProcess;
import java.io.IOException;
import java.lang.System.Logger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Core service managing JVM discovery and connection lifecycle using the JDK Attach API. */
public class JvmAttachService {

    static final Duration DEFAULT_ATTACH_TIMEOUT = Duration.ofSeconds(5);

    private static final Logger LOGGER = System.getLogger(JvmAttachService.class.getName());
    private static final Pattern JAVA_HOME_VERSION =
            Pattern.compile(
                    "(?i)(?:^|[/\\\\])(?:jdk|jre|java)[-_]?(?<version>(?:1\\.)?\\d+(?:[._]\\d+)*)(?:[-_](?:hotspot|openjdk|oracle|temurin|zulu|corretto|liberica|graalvm)[^/\\\\]*)?[/\\\\]bin[/\\\\]java(?:\\.exe)?$");

    // macOS JDK/JRE bundle layout: .../<name>.jdk/Contents/Home/bin/java (also .jre).
    private static final Pattern MACOS_BUNDLE =
            Pattern.compile(
                    "(?i)[/\\\\](?<dir>[^/\\\\]+)\\.(?:jdk|jre)[/\\\\]Contents[/\\\\]Home[/\\\\]bin[/\\\\]java(?:\\.exe)?$");

    // Version-manager layout (SDKMAN, asdf, mise, jabba): .../java/<install-dir>/bin/java.
    private static final Pattern VERSION_MANAGER_DIR =
            Pattern.compile(
                    "(?i)[/\\\\]java[/\\\\](?<dir>[^/\\\\]+)[/\\\\]bin[/\\\\]java(?:\\.exe)?$");

    // Version token inside an install-directory name: an optional known vendor prefix followed by
    // the version digits (e.g. 21.0.2-tem, corretto-21.0.2, temurin-21).
    private static final Pattern DISTRO_DIR_VERSION =
            Pattern.compile(
                    "(?i)^(?:(?:adoptopenjdk|adoptium|temurin|corretto|zulu|liberica|graalvm|openjdk|oracle|semeru|microsoft|dragonwell|sapmachine|hotspot|jdk|jre|java)[-_]?)?(?<version>\\d+(?:[._]\\d+)*)");

    @FunctionalInterface
    interface AttachFunction {
        VirtualMachine attach(String pid) throws AttachNotSupportedException, IOException;
    }

    private final Function<Long, Optional<ProcessHandle>> processLookup;
    private final Supplier<ProcessHandle> currentProcessSupplier;
    private final AttachFunction attachFunction;
    private final Duration attachTimeout;

    public JvmAttachService() {
        this(ProcessHandle::of, ProcessHandle::current);
    }

    JvmAttachService(
            Function<Long, Optional<ProcessHandle>> processLookup,
            Supplier<ProcessHandle> currentProcessSupplier) {
        this(processLookup, currentProcessSupplier, VirtualMachine::attach, DEFAULT_ATTACH_TIMEOUT);
    }

    JvmAttachService(
            Function<Long, Optional<ProcessHandle>> processLookup,
            Supplier<ProcessHandle> currentProcessSupplier,
            AttachFunction attachFunction,
            Duration attachTimeout) {
        this.processLookup =
                Objects.requireNonNull(processLookup, "processLookup must not be null");
        this.currentProcessSupplier =
                Objects.requireNonNull(
                        currentProcessSupplier, "currentProcessSupplier must not be null");
        this.attachFunction =
                Objects.requireNonNull(attachFunction, "attachFunction must not be null");
        if (attachTimeout == null || attachTimeout.isNegative() || attachTimeout.isZero()) {
            throw new IllegalArgumentException("attachTimeout must be positive");
        }
        this.attachTimeout = attachTimeout;
    }

    public List<JvmProcess> listJvms() {
        long start = System.nanoTime();
        List<JvmProcess> result = new ArrayList<>();
        List<VirtualMachineDescriptor> descriptors = VirtualMachine.list();

        for (VirtualMachineDescriptor desc : descriptors) {
            String pidStr = desc.id();
            long pid;
            try {
                pid = Long.parseLong(pidStr);
            } catch (NumberFormatException e) {
                continue;
            }

            String displayName = Objects.toString(desc.displayName(), "");
            String mainClass = extractMainClass(displayName);

            ProcessHandle currentProcess = currentProcessSupplier.get();
            long currentPid = currentProcess.pid();
            boolean isSelf = (pid == currentPid);
            Optional<ProcessHandle> processHandle = processLookup.apply(pid);
            Framework framework =
                    FrameworkDetector.detect(displayName, mainClass, resolveWorkingDirectory(pid));

            boolean isAttachable =
                    processHandle.isPresent()
                            && (isSelf
                                    || (processHandle.get().isAlive()
                                            && !isCrossUser(
                                                    currentProcess.info().user(),
                                                    processHandle.get().info().user())));

            String javaVersion =
                    isSelf
                            ? System.getProperty("java.version")
                            : inferJavaVersion(
                                    processHandle.flatMap(handle -> handle.info().command()));

            result.add(
                    new JvmProcess(
                            pid, displayName, mainClass, javaVersion, framework, isAttachable));
        }

        long durationMs = (System.nanoTime() - start) / 1_000_000;
        LOGGER.log(Logger.Level.DEBUG, "Discovered {0} JVMs in {1} ms", result.size(), durationMs);

        return result;
    }

    /**
     * Infers a Java version from a recognizable Java installation directory without attaching to
     * the target process. The existing {@code "unknown"} value is retained when the executable path
     * does not provide a sufficiently strong signal.
     */
    String inferJavaVersion(Optional<String> command) {
        if (command.isEmpty() || command.get().isBlank()) {
            return "unknown";
        }

        String path = command.get();

        // 1. Vendor-prefixed jdk/jre/java directory immediately above bin/ (Linux packages,
        // Windows).
        Matcher matcher = JAVA_HOME_VERSION.matcher(path);
        if (matcher.find()) {
            return matcher.group("version");
        }

        // 2. macOS bundle: <name>.jdk/Contents/Home/bin/java (the version lives in <name>).
        Matcher macos = MACOS_BUNDLE.matcher(path);
        if (macos.find()) {
            String version = versionFromDirName(macos.group("dir"));
            if (version != null) {
                return version;
            }
        }

        // 3. Version managers: .../java/<install-dir>/bin/java (SDKMAN, asdf, mise, jabba).
        Matcher managed = VERSION_MANAGER_DIR.matcher(path);
        if (managed.find()) {
            String version = versionFromDirName(managed.group("dir"));
            if (version != null) {
                return version;
            }
        }

        return "unknown";
    }

    /**
     * Extracts a version token from a JDK installation directory name, accepting either a leading
     * semantic version (SDKMAN style, e.g. {@code 21.0.2-tem}) or a known vendor prefix followed by
     * a version (e.g. {@code corretto-21.0.2}, {@code temurin-21}). Returns {@code null} when the
     * name carries no recognizable version so unrelated directories remain {@code "unknown"}.
     */
    private static String versionFromDirName(String dirName) {
        Matcher matcher = DISTRO_DIR_VERSION.matcher(dirName);
        return matcher.find() ? matcher.group("version") : null;
    }

    public AttachResult attach(String pid) {
        if (pid == null || pid.isBlank()) {
            return AttachResult.error(pid, "PID cannot be null or empty.");
        }

        long requestedPid;
        try {
            requestedPid = Long.parseLong(pid);
        } catch (NumberFormatException e) {
            return AttachResult.error(pid, "PID must be numeric.");
        }

        if (requestedPid <= 0) {
            return AttachResult.error(pid, "PID must be a positive number.");
        }

        if (requestedPid == currentProcessSupplier.get().pid()) {
            // Self-attachment is blocked by default on modern JDKs
            // (jdk.attach.allowAttachSelf=false),
            // so self-inspection must not go through the Attach API.
            return AttachResult.self(pid);
        }

        Optional<ProcessHandle> processHandle = processLookup.apply(requestedPid);
        if (processHandle.isPresent()) {
            if (!processHandle.get().isAlive()) {
                return AttachResult.processNotFound(pid);
            }
            Optional<String> currentUser = currentProcessSupplier.get().info().user();
            Optional<String> targetUser = processHandle.get().info().user();
            if (isCrossUser(currentUser, targetUser)) {
                String targetUserName = targetUser.orElse("unknown");
                return AttachResult.permissionDenied(
                        pid,
                        "Target JVM process is owned by a different user ("
                                + targetUserName
                                + "). Cross-user attachment is prohibited.");
            }
        }

        return attachWithTimeout(pid);
    }

    private AttachResult attachWithTimeout(String pid) {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        AtomicBoolean abandoned = new AtomicBoolean();
        AtomicReference<VirtualMachine> pendingVm = new AtomicReference<>();
        try {
            Future<VirtualMachine> future =
                    executor.submit(
                            () -> {
                                VirtualMachine vm = attachFunction.attach(pid);
                                pendingVm.set(vm);
                                // Publish before checking abandonment so cancellation cannot miss a
                                // late result.
                                if (abandoned.get()) {
                                    detachAbandonedVm(pendingVm.getAndSet(null), pid);
                                }
                                return vm;
                            });
            try {
                VirtualMachine vm = future.get(attachTimeout.toNanos(), TimeUnit.NANOSECONDS);
                pendingVm.getAndSet(null); // Ownership passes to the caller.
                return AttachResult.success(pid, vm);
            } catch (TimeoutException e) {
                abandoned.set(true);
                future.cancel(true);
                detachAbandonedVm(pendingVm.getAndSet(null), pid);
                return AttachResult.error(
                        pid,
                        "Timed out after "
                                + attachTimeout.toMillis()
                                + "ms attaching to PID "
                                + pid);
            } catch (InterruptedException e) {
                abandoned.set(true);
                future.cancel(true);
                detachAbandonedVm(pendingVm.getAndSet(null), pid);
                Thread.currentThread().interrupt();
                return AttachResult.error(pid, "Interrupted while attaching to PID " + pid);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception exception) {
                    return mapAttachException(pid, exception);
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                return AttachResult.error(
                        pid,
                        "Unexpected error attaching to PID "
                                + pid
                                + ": "
                                + (cause != null ? cause.getMessage() : ""));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void detachAbandonedVm(VirtualMachine vm, String pid) {
        if (vm != null) {
            try {
                vm.detach();
            } catch (IOException | RuntimeException e) {
                LOGGER.log(
                        Logger.Level.DEBUG,
                        "Could not detach an abandoned VirtualMachine for PID " + pid,
                        e);
            }
        }
    }

    AttachResult mapAttachException(String pid, Exception e) {
        if (e instanceof AttachNotSupportedException) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.toLowerCase(Locale.ROOT).contains("different")
                    || msg.toLowerCase(Locale.ROOT).contains("namespace")) {
                return AttachResult.unsupportedNamespace(pid, msg);
            }
            return AttachResult.error(pid, "Attach not supported for PID " + pid + ": " + msg);
        } else if (e instanceof IOException) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            String lower = msg.toLowerCase(Locale.ROOT);
            if (lower.contains("permission denied") || lower.contains("access denied")) {
                return AttachResult.permissionDenied(pid, msg);
            }
            if (lower.contains("no such process") || lower.contains("not found")) {
                return AttachResult.processNotFound(pid);
            }
            return AttachResult.error(pid, "I/O failure attaching to PID " + pid + ": " + msg);
        } else {
            return AttachResult.error(
                    pid,
                    "Unexpected error attaching to PID "
                            + pid
                            + ": "
                            + (e != null ? e.getMessage() : ""));
        }
    }

    static boolean isCrossUser(
            java.util.Optional<String> currentUser, java.util.Optional<String> targetUser) {
        if (currentUser.isPresent() && targetUser.isPresent()) {
            if (System.getProperty("os.name", "").startsWith("Windows")) {
                return !currentUser.get().equalsIgnoreCase(targetUser.get());
            }
            return !currentUser.get().equals(targetUser.get());
        }
        return false;
    }

    public void detach(VirtualMachine vm) {
        if (vm != null) {
            try {
                vm.detach();
            } catch (IOException e) {
                // Detach errors are suppressed to ensure graceful cleanup
                LOGGER.log(Logger.Level.DEBUG, "Failed to detach from JVM " + vm.id(), e);
            }
        }
    }

    String extractMainClass(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return "Unknown";
        }

        String command = displayName.trim();

        // Handle "-jar " prefix explicitly
        if (command.toLowerCase(Locale.ROOT).startsWith("-jar ")) {
            command = command.substring(5).trim();
        }

        // Java 9+ modular launches name "module/Main" after -m, --module or --module=
        if (command.startsWith("-m ")) {
            command = command.substring(3).trim();
        } else if (command.startsWith("--module ")) {
            command = command.substring(9).trim();
        } else if (command.startsWith("--module=")) {
            command = command.substring(9).trim();
        }

        String launchTarget = firstToken(command);
        if (launchTarget.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return stripJarPath(launchTarget);
        }

        return launchTarget;
    }

    private String firstToken(String command) {
        if (command.startsWith("\"")) {
            int closingQuote = command.indexOf('"', 1);
            if (closingQuote > 0) {
                return command.substring(1, closingQuote);
            }
        }

        int spaceIndex = command.indexOf(' ');
        return spaceIndex == -1 ? command : command.substring(0, spaceIndex);
    }

    private Path resolveWorkingDirectory(long pid) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            return null;
        }
        Path procWorkingDirectory = Path.of("/proc", Long.toString(pid), "cwd");
        try {
            return Files.isDirectory(procWorkingDirectory)
                    ? procWorkingDirectory.toRealPath()
                    : null;
        } catch (IOException | SecurityException e) {
            LOGGER.log(Logger.Level.DEBUG, "Failed to resolve working directory for PID " + pid, e);
            return null;
        }
    }

    private String stripJarPath(String token) {
        int lastSlash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        return lastSlash >= 0 ? token.substring(lastSlash + 1) : token;
    }
}
