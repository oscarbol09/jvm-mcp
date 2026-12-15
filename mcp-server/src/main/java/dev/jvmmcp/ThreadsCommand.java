package dev.jvmmcp;

import dev.jvmmcp.core.attach.AttachResult;
import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.jmx.JmxConnectionManager;
import dev.jvmmcp.core.jmx.ThreadMXBeanClient;
import dev.jvmmcp.core.model.*;
import dev.jvmmcp.core.util.SimpleJson;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

@Command(
        name = "threads",
        aliases = {"thread", "th"},
        description =
                "Inspects JVM thread states, captures thread dumps, detects deadlocks, and ranks top CPU threads",
        mixinStandardHelpOptions = true)
public class ThreadsCommand implements Callable<Integer> {

    private static final System.Logger LOG = System.getLogger(ThreadsCommand.class.getName());

    @Parameters(index = "0", description = "Target JVM Process ID (PID)")
    long pid;

    @ArgGroup(multiplicity = "0..1")
    ThreadFlags threadFlags;

    /**
     * Null when the flag is absent, so an explicit {@code --threshold-ms 0} ("list every blocked
     * thread") stays distinguishable from a plain summary request.
     */
    @Option(
            names = {"--threshold-ms", "-t"},
            description =
                    "Threshold for blocked threads in ms; an explicit value lists blocked threads "
                            + "(0 means every blocked thread)")
    Long threshold;

    @Option(
            names = {"--json"},
            description = "Output JSON; with --dump and a positive threshold, include both reports")
    boolean json;

    @Option(
            names = {"--virtual"},
            description =
                    "Include virtual-thread counts or details in summary/dump (Java 21+; may create a large diagnostic dump)")
    boolean includeVirtualThreads;

    private final JvmAttachService attachService;

    public ThreadsCommand() {
        this.attachService = new JvmAttachService();
        this.threadFlags = new ThreadFlags();
    }

    public ThreadsCommand(JvmAttachService attachService) {
        this.attachService = attachService;
        this.threadFlags = new ThreadFlags();
    }

    @Override
    public Integer call() {
        if (pid <= 0) {
            System.err.println("[jvm-mcp] Error: A valid target PID must be specified.");
            return 1;
        }

        if (threshold != null && threshold < 0) {
            System.err.println(
                    "[jvm-mcp] Error: --threshold-ms must not be negative (got "
                            + threshold
                            + ").");
            return 1;
        }

        ThreadFlags flags = threadFlags != null ? threadFlags : new ThreadFlags();

        if (threshold != null && (flags.deadlocksOnly || flags.topCpu)) {
            System.err.println(
                    "[jvm-mcp] Error: --threshold-ms cannot be combined with --deadlocks or"
                            + " --top-cpu.");
            return 1;
        }

        long blockedThreshold = threshold != null ? threshold : 0L;

        try {
            AttachResult attachResult = attachService.attach(String.valueOf(pid));

            if (!attachResult.isSuccessful()) {
                System.err.println("[jvm-mcp] " + attachResult.message());
                return 1;
            }

            com.sun.tools.attach.VirtualMachine vm = attachResult.virtualMachine().orElse(null);
            boolean[] jmxManagerOwnsVm = {false};

            try {
                try (JmxConnectionManager jmxManager =
                        vm != null
                                ? JmxConnectionManager.connect(vm, pid)
                                : JmxConnectionManager.connectLocal()) {
                    jmxManagerOwnsVm[0] = true;

                    ThreadMXBeanClient client = createThreadMXBeanClient(jmxManager);
                    String javaSpecificationVersion =
                            includeVirtualThreads ? getJavaSpecificationVersion(vm) : null;

                    if (flags.deadlocksOnly) {
                        if (json) {
                            System.out.println(SimpleJson.toJson(client.detectDeadlocks()));
                        } else {
                            printDeadlocks(client);
                        }
                        return 0;
                    }

                    if (flags.topCpu) {
                        if (json) {
                            System.out.println(SimpleJson.toJson(client.getTopCpuThreads(pid, 5)));
                        } else {
                            printTopCpuThreads(client);
                        }
                        return 0;
                    }

                    if (threshold != null || flags.blockedOnly) {
                        if (json) {
                            List<BlockedThreadDetail> blocked =
                                    client.findBlockedThreads(blockedThreshold);
                            if (flags.dump) {
                                ThreadDump dump =
                                        collectThreadDump(client, javaSpecificationVersion);
                                System.out.println(
                                        SimpleJson.toJson(
                                                Map.of(
                                                        "blockedThreads",
                                                        blocked,
                                                        "threadDump",
                                                        dump)));
                            } else {
                                System.out.println(SimpleJson.toJson(blocked));
                            }
                            return 0;
                        }
                        printBlockedThreads(client, blockedThreshold);
                    }

                    if (flags.dump) {
                        if (json) {
                            System.out.println(
                                    SimpleJson.toJson(
                                            collectThreadDump(client, javaSpecificationVersion)));
                            return 0;
                        }
                        printThreadDump(client, javaSpecificationVersion);
                    }

                    if (json) {
                        ThreadSummary summary =
                                includeVirtualThreads
                                        ? client.getThreadSummary(
                                                pid, true, javaSpecificationVersion)
                                        : client.getThreadSummary(pid);
                        System.out.println(SimpleJson.toJson(summary));
                        return 0;
                    }

                    if (!flags.blockedOnly
                            && !flags.deadlocksOnly
                            && !flags.dump
                            && threshold == null) {
                        printThreadSummary(client, javaSpecificationVersion);
                        printDeadlocks(client);
                    }

                    return 0;
                }
            } finally {
                if (vm != null && !jmxManagerOwnsVm[0]) {
                    try {
                        attachService.detach(vm);
                    } catch (Exception e) {
                        LOG.log(
                                System.Logger.Level.DEBUG,
                                "Failed to detach from JVM pid=" + pid + " during cleanup",
                                e);
                    }
                }
            }
        } catch (LinkageError e) {
            return AttachApiErrors.reportUnavailable(e);
        } catch (Exception e) {
            System.err.println("[jvm-mcp] Error querying thread metrics: " + e.getMessage());
            return 1;
        }
    }

    private void printThreadSummary(ThreadMXBeanClient client, String javaSpecificationVersion)
            throws Exception {
        ThreadSummary summary =
                includeVirtualThreads
                        ? client.getThreadSummary(pid, true, javaSpecificationVersion)
                        : client.getThreadSummary(pid);

        System.out.println("=".repeat(80));
        System.out.printf(" JVM THREAD DIAGNOSTICS FOR PID %d%n", pid);
        System.out.println("=".repeat(80));
        System.out.printf(
                "Total Threads : %-6d (Peak: %d, Daemon: %d)%n",
                summary.totalCount(), summary.peakCount(), summary.daemonCount());
        System.out.printf(
                "RUNNABLE      : %-6d WAITING : %-6d%n",
                summary.runnableCount(), summary.waitingCount());
        System.out.printf(
                "TIMED_WAITING : %-6d BLOCKED : %-6d%n",
                summary.timedWaitingCount(), summary.blockedCount());
        if (summary.virtualThreads() != null) {
            System.out.printf("Virtual Threads: %d%n", summary.virtualThreads().totalCount());
        }
    }

    private String getJavaSpecificationVersion(com.sun.tools.attach.VirtualMachine vm) {
        try {
            return vm == null
                    ? System.getProperty("java.specification.version")
                    : vm.getSystemProperties().getProperty("java.specification.version");
        } catch (Exception e) {
            LOG.log(
                    System.Logger.Level.DEBUG,
                    "Failed to read java.specification.version from target JVM pid=" + pid,
                    e);
            return null;
        }
    }

    private void printDeadlocks(ThreadMXBeanClient client) throws Exception {
        DeadlockReport report = client.detectDeadlocks();

        System.out.println("-".repeat(80));
        System.out.printf("DEADLOCK STATUS: %s%n", report.status());
        if ("DETECTED".equals(report.status())) {
            System.out.printf("Deadlock Count : %d threads involved%n", report.deadlockCount());
            System.out.printf("Recommendation : %s%n", report.recommendation());
            System.out.println("-".repeat(80));
            System.out.printf(
                    "%-10s %-25s %-30s %s%n",
                    "THREAD ID", "THREAD NAME", "WAITING FOR", "STACK TOP");
            System.out.println("-".repeat(80));
            for (DeadlockedThreadDetail detail : report.chain()) {
                System.out.printf(
                        "%-10d %-25s %-30s %s%n",
                        detail.threadId(),
                        detail.threadName(),
                        detail.waitingToAcquire(),
                        detail.stackTop());
            }
        } else {
            System.out.println("No deadlocked threads detected.");
        }
    }

    private ThreadDump collectThreadDump(ThreadMXBeanClient client, String javaSpecificationVersion)
            throws Exception {
        return includeVirtualThreads
                ? client.getThreadDump(pid, true, true, true, javaSpecificationVersion)
                : client.getThreadDump(pid);
    }

    private void printBlockedThreads(ThreadMXBeanClient client, long minBlockedMs)
            throws Exception {
        List<BlockedThreadDetail> blocked = client.findBlockedThreads(minBlockedMs);

        System.out.println("=".repeat(80));
        System.out.printf(" BLOCKED THREADS FOR PID %d (%d found)%n", pid, blocked.size());
        System.out.println("=".repeat(80));

        for (BlockedThreadDetail b : blocked) {
            System.out.printf("Thread #%d [%s]%n", b.threadId(), b.threadName());
            System.out.printf(
                    "  Waiting on lock: %s (Held by: %s)%n",
                    b.lockName(),
                    b.lockOwnerName() != null
                            ? b.lockOwnerName() + " [ID " + b.lockOwnerId() + "]"
                            : "None");
            System.out.printf(
                    "  Blocked: %s (count: %d)%n",
                    b.blockedTimeMs() != null
                            ? b.blockedTimeMs() + " ms"
                            : "Contention timing not monitored",
                    b.blockedCount());
            System.out.println("  Stack:");
            for (ThreadStackFrame f : b.stackTrace()) {
                System.out.println("    at " + f);
            }
            System.out.println();
        }
    }

    private void printTopCpuThreads(ThreadMXBeanClient client) throws Exception {
        List<ThreadDetail> topThreads = client.getTopCpuThreads(pid, 5);

        System.out.println("=".repeat(100));
        System.out.printf(" TOP CPU THREADS FOR PID %d%n", pid);
        System.out.println("Sorted by cumulative CPU time since each thread started.");
        System.out.println("=".repeat(100));

        if (topThreads.isEmpty()) {
            System.out.println(
                    "Thread CPU-time monitoring is unsupported, disabled, or unavailable "
                            + "for active threads.");
            return;
        }

        System.out.printf(
                Locale.ROOT,
                "%-10s %-32s %-14s %-14s %s%n",
                "THREAD ID",
                "THREAD NAME",
                "CPU TIME (ms)",
                "USER TIME (ms)",
                "STATE");
        for (ThreadDetail thread : topThreads) {
            System.out.printf(
                    Locale.ROOT,
                    "%-10d %-32s %-14.3f %-14s %s%n",
                    thread.threadId(),
                    thread.threadName(),
                    thread.cpuTimeNs() / 1_000_000.0,
                    thread.userTimeNs() != null
                            ? String.format(Locale.ROOT, "%.3f", thread.userTimeNs() / 1_000_000.0)
                            : "N/A",
                    thread.state());
        }
    }

    private void printThreadDump(ThreadMXBeanClient client, String javaSpecificationVersion)
            throws Exception {
        ThreadDump dump =
                includeVirtualThreads
                        ? client.getThreadDump(pid, true, true, true, javaSpecificationVersion)
                        : client.getThreadDump(pid);

        System.out.println("=".repeat(80));
        System.out.printf(
                " THREAD DUMP FOR PID %d (Timestamp: %s, Total: %d)%n",
                pid, dump.timestamp(), dump.totalCount());
        System.out.println("=".repeat(80));

        for (ThreadDetail t : dump.threads()) {
            System.out.printf("\"%s\" #%d [%s]%n", t.threadName(), t.threadId(), t.state());
            if (t.lockName() != null) {
                if (t.lockOwnerId() != null) {
                    System.out.printf(
                            "  waiting on %s held by %s (ID %s)%n",
                            t.lockName(), t.lockOwnerName(), t.lockOwnerId());
                } else {
                    System.out.printf("  waiting on %s%n", t.lockName());
                }
            }
            for (ThreadStackFrame frame : t.stackTrace()) {
                System.out.println("    at " + frame);
            }
            System.out.println();
        }

        if (dump.virtualThreads() != null && !dump.virtualThreads().isEmpty()) {
            System.out.println("-".repeat(80));
            System.out.printf(" VIRTUAL THREADS (%d found)%n", dump.virtualThreads().size());
            System.out.println("-".repeat(80));
            for (ThreadDetail t : dump.virtualThreads()) {
                System.out.printf("\"%s\" #%d [%s]%n", t.threadName(), t.threadId(), t.state());
                for (ThreadStackFrame frame : t.stackTrace()) {
                    System.out.println("    at " + frame);
                }
                System.out.println();
            }
        }
    }

    protected ThreadMXBeanClient createThreadMXBeanClient(JmxConnectionManager jmxManager) {
        return new ThreadMXBeanClient(jmxManager.getMBeanServerConnection());
    }
}
