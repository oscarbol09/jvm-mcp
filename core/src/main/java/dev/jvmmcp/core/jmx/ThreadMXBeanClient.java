package dev.jvmmcp.core.jmx;

import dev.jvmmcp.core.model.*;
import dev.jvmmcp.core.port.ThreadDiagnosticPort;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import javax.management.MBeanServerConnection;

/**
 * Diagnostic client querying JVM Threading MXBean for thread dumps, deadlock detection, and lock
 * contention analysis.
 */
public class ThreadMXBeanClient implements ThreadDiagnosticPort {

    private static final int THREAD_INFO_BATCH_SIZE = 500;
    private static final Logger LOGGER = System.getLogger(ThreadMXBeanClient.class.getName());

    private final MBeanServerConnection mbsc;
    private final VirtualThreadDumpReader virtualThreadReader;

    public ThreadMXBeanClient(MBeanServerConnection mbsc) {
        this(mbsc, new VirtualThreadDumpReader(mbsc));
    }

    public ThreadMXBeanClient(
            MBeanServerConnection mbsc, VirtualThreadDumpReader virtualThreadReader) {
        if (mbsc == null) {
            throw new IllegalArgumentException("MBeanServerConnection cannot be null.");
        }
        this.mbsc = mbsc;
        this.virtualThreadReader = virtualThreadReader;
    }

    public ThreadSummary getThreadSummary(long pid) throws IOException {
        return getThreadSummary(pid, false, null);
    }

    public ThreadSummary getThreadSummary(
            long pid, boolean includeVirtualThreads, String javaSpecificationVersion)
            throws IOException {
        ThreadMXBean threadMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);

        int totalCount = threadMXBean.getThreadCount();
        int daemonCount = threadMXBean.getDaemonThreadCount();
        int peakCount = threadMXBean.getPeakThreadCount();
        long totalStarted = threadMXBean.getTotalStartedThreadCount();

        long[] threadIds = threadMXBean.getAllThreadIds();
        if (threadIds == null) {
            // a proxy to a restricted or exiting JVM can return null instead of an empty array
            threadIds = new long[0];
        }

        int runnable = 0;
        int blocked = 0;
        int waiting = 0;
        int timedWaiting = 0;

        // Chunking to prevent massive JMX serialization and GC pressure on target JVM
        // Using maxDepth 0 avoids heavy stack trace generation.
        for (int i = 0; i < threadIds.length; i += THREAD_INFO_BATCH_SIZE) {
            int end = Math.min(threadIds.length, i + THREAD_INFO_BATCH_SIZE);
            long[] chunk = Arrays.copyOfRange(threadIds, i, end);
            ThreadInfo[] chunkInfos = threadMXBean.getThreadInfo(chunk, 0);
            if (chunkInfos == null) continue;

            for (ThreadInfo info : chunkInfos) {
                if (info == null) continue;

                switch (info.getThreadState()) {
                    case RUNNABLE -> runnable++;
                    case BLOCKED -> blocked++;
                    case WAITING -> waiting++;
                    case TIMED_WAITING -> timedWaiting++;
                    default -> {}
                }
            }
        }

        VirtualThreadSummary virtualThreads = null;
        if (includeVirtualThreads
                && virtualThreadReader != null
                && supportsVirtualThreads(javaSpecificationVersion)) {
            try {
                virtualThreads =
                        virtualThreadReader.readVirtualThreadSummary(threadIds).orElse(null);
            } catch (VirtualThreadDumpReader.DumpTooLargeException e) {
                throw e;
            } catch (Exception e) {
                // Keep virtualThreads as null to explicitly signal unavailable/unsupported
                LOGGER.log(Logger.Level.DEBUG, "Could not read the virtual thread summary", e);
            }
        }

        return new ThreadSummary(
                pid,
                totalCount,
                daemonCount,
                peakCount,
                totalStarted,
                runnable,
                blocked,
                waiting,
                timedWaiting,
                virtualThreads);
    }

    static boolean supportsVirtualThreads(String javaSpecificationVersion) {
        if (javaSpecificationVersion == null || javaSpecificationVersion.isBlank()) {
            return false;
        }
        String version = javaSpecificationVersion.trim();
        if (version.startsWith("1.")) {
            version = version.substring(2);
        }
        int separator = version.indexOf('.');
        String major = separator >= 0 ? version.substring(0, separator) : version;
        try {
            return Integer.parseInt(major) >= 21;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public ThreadDump getThreadDump(long pid) throws IOException {
        return getThreadDump(pid, true, true);
    }

    public ThreadDump getThreadDump(long pid, boolean lockedMonitors, boolean lockedSynchronizers)
            throws IOException {
        return getThreadDump(pid, lockedMonitors, lockedSynchronizers, false, null);
    }

    public ThreadDump getThreadDump(
            long pid,
            boolean lockedMonitors,
            boolean lockedSynchronizers,
            boolean includeVirtualThreads,
            String javaSpecificationVersion)
            throws IOException {
        ThreadMXBean threadMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);

        ThreadInfo[] threadInfos = threadMXBean.dumpAllThreads(lockedMonitors, lockedSynchronizers);
        if (threadInfos == null) {
            return new ThreadDump(pid, Instant.now(), 0, List.of());
        }

        boolean cpuTimeEnabled = enableThreadCpuTimeMonitoring(threadMXBean);
        List<ThreadDetail> threadDetails =
                Arrays.stream(threadInfos)
                        .filter(Objects::nonNull)
                        .map(info -> toThreadDetail(threadMXBean, info, cpuTimeEnabled))
                        .toList();

        List<ThreadDetail> virtualThreads = null;
        if (includeVirtualThreads
                && virtualThreadReader != null
                && supportsVirtualThreads(javaSpecificationVersion)) {
            try {
                long[] threadIds = threadMXBean.getAllThreadIds();
                virtualThreads = virtualThreadReader.readVirtualThreads(threadIds).orElse(null);
            } catch (VirtualThreadDumpReader.DumpTooLargeException e) {
                throw e;
            } catch (Exception e) {
                virtualThreads = null;
                LOGGER.log(Logger.Level.DEBUG, "Could not read the virtual thread dump", e);
            }
        }

        return new ThreadDump(
                pid, Instant.now(), threadDetails.size(), threadDetails, virtualThreads);
    }

    /**
     * Returns active platform threads ordered by their cumulative CPU time since thread start.
     * CPU-time monitoring is enabled on the target JVM when supported. Threads for which the target
     * JVM cannot provide a CPU-time reading are omitted from the result. This is a lifetime total,
     * not an interval CPU-utilization percentage.
     *
     * @param pid target process ID
     * @param limit maximum number of threads to return; non-positive values return an empty list
     */
    public List<ThreadDetail> getTopCpuThreads(long pid, int limit) throws IOException {
        if (limit <= 0) {
            return List.of();
        }

        ThreadMXBean threadMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);
        if (!enableThreadCpuTimeMonitoring(threadMXBean)) {
            return List.of();
        }

        long[] threadIds = threadMXBean.getAllThreadIds();
        if (threadIds == null || threadIds.length == 0) {
            return List.of();
        }

        BatchCpuTimes batch = readBatchCpuTimes(threadIds);
        List<ThreadCpuSample> samples = new ArrayList<>(threadIds.length);
        for (int i = 0; i < threadIds.length; i++) {
            long id = threadIds[i];
            Long userTimeNs =
                    batch == null
                            ? readThreadCpuTime(threadMXBean, id, true)
                            : availableCpuTime(batch.userTimeNs()[i]);
            Long cpuTimeNs =
                    batch == null
                            ? readThreadCpuTime(threadMXBean, id, false)
                            : availableCpuTime(batch.cpuTimeNs()[i]);
            if (cpuTimeNs != null) {
                samples.add(new ThreadCpuSample(id, cpuTimeNs, userTimeNs));
            }
        }
        List<ThreadCpuSample> topSamples =
                samples.stream()
                        .sorted(Comparator.comparingLong(ThreadCpuSample::cpuTimeNs).reversed())
                        .limit(limit)
                        .toList();
        if (topSamples.isEmpty()) {
            return List.of();
        }

        long[] topIds = topSamples.stream().mapToLong(ThreadCpuSample::threadId).toArray();
        ThreadInfo[] threadInfos = threadMXBean.getThreadInfo(topIds, 10);
        if (threadInfos == null) {
            return List.of();
        }
        List<ThreadDetail> details = new ArrayList<>(threadInfos.length);
        for (int i = 0; i < threadInfos.length; i++) {
            ThreadInfo info = threadInfos[i];
            if (info != null) {
                ThreadCpuSample sample = topSamples.get(i);
                details.add(ThreadDetail.from(info, sample.cpuTimeNs(), sample.userTimeNs()));
            }
        }
        return List.copyOf(details);
    }

    private record BatchCpuTimes(long[] userTimeNs, long[] cpuTimeNs) {}

    private record ThreadCpuSample(long threadId, long cpuTimeNs, Long userTimeNs) {}

    private BatchCpuTimes readBatchCpuTimes(long[] threadIds) throws IOException {
        try {
            var extendedBean =
                    ManagementFactory.newPlatformMXBeanProxy(
                            mbsc,
                            ManagementFactory.THREAD_MXBEAN_NAME,
                            com.sun.management.ThreadMXBean.class);
            // Sample user time before total CPU time, as in the per-thread path.
            long[] userTimes = extendedBean.getThreadUserTime(threadIds);
            long[] cpuTimes = extendedBean.getThreadCpuTime(threadIds);
            if (userTimes == null
                    || cpuTimes == null
                    || userTimes.length != threadIds.length
                    || cpuTimes.length != threadIds.length) {
                // A restricted or exiting target can answer with null or a short array.
                return null;
            }
            return new BatchCpuTimes(userTimes, cpuTimes);
        } catch (IllegalArgumentException
                | SecurityException
                | UnsupportedOperationException ignored) {
            // Use the standard per-thread API if the target cannot serve the batch operations.
            return null;
        }
    }

    private ThreadDetail toThreadDetail(
            ThreadMXBean threadMXBean, ThreadInfo info, boolean cpuTimeEnabled) {
        if (!cpuTimeEnabled) {
            return ThreadDetail.from(info);
        }

        // User time is a subset of total CPU time. Read it first to avoid a newer user-time value
        // appearing greater than an older total CPU-time value in the same snapshot.
        Long userTimeNs = readThreadCpuTime(threadMXBean, info.getThreadId(), true);
        Long cpuTimeNs = readThreadCpuTime(threadMXBean, info.getThreadId(), false);
        return ThreadDetail.from(info, cpuTimeNs, userTimeNs);
    }

    private boolean enableThreadCpuTimeMonitoring(ThreadMXBean threadMXBean) {
        try {
            if (!threadMXBean.isThreadCpuTimeSupported()) {
                return false;
            }
            if (!threadMXBean.isThreadCpuTimeEnabled()) {
                threadMXBean.setThreadCpuTimeEnabled(true);
            }
            return threadMXBean.isThreadCpuTimeEnabled();
        } catch (SecurityException | UnsupportedOperationException e) {
            // Monitoring may be prohibited by the target JVM's security configuration.
            LOGGER.log(Logger.Level.DEBUG, "Could not enable thread CPU-time monitoring", e);
            return false;
        }
    }

    private boolean enableContentionMonitoringIfSupported(ThreadMXBean threadMXBean) {
        try {
            if (!threadMXBean.isThreadContentionMonitoringSupported()) {
                return false;
            }
            if (!threadMXBean.isThreadContentionMonitoringEnabled()) {
                threadMXBean.setThreadContentionMonitoringEnabled(true);
            }
            return threadMXBean.isThreadContentionMonitoringEnabled();
        } catch (SecurityException | UnsupportedOperationException e) {
            // A read-only target cannot turn monitoring on; blocked times are then unknown.
            LOGGER.log(Logger.Level.DEBUG, "Could not enable thread contention monitoring", e);
            return false;
        }
    }

    private Long readThreadCpuTime(ThreadMXBean threadMXBean, long threadId, boolean userTime) {
        try {
            long timeNs =
                    userTime
                            ? threadMXBean.getThreadUserTime(threadId)
                            : threadMXBean.getThreadCpuTime(threadId);
            return availableCpuTime(timeNs);
        } catch (SecurityException | UnsupportedOperationException e) {
            LOGGER.log(Logger.Level.DEBUG, "Could not read the CPU time of thread " + threadId, e);
            return null;
        }
    }

    private static Long availableCpuTime(long timeNs) {
        return timeNs >= 0 ? timeNs : null;
    }

    public DeadlockReport detectDeadlocks() throws IOException {
        ThreadMXBean threadMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);

        long[] deadlockedIds = threadMXBean.findDeadlockedThreads();
        if (deadlockedIds == null || deadlockedIds.length == 0) {
            deadlockedIds = threadMXBean.findMonitorDeadlockedThreads();
        }

        if (deadlockedIds == null || deadlockedIds.length == 0) {
            return DeadlockReport.none();
        }

        ThreadInfo[] deadlockedInfos = threadMXBean.getThreadInfo(deadlockedIds, true, true);
        if (deadlockedInfos == null || deadlockedInfos.length == 0) {
            return DeadlockReport.none();
        }

        List<DeadlockedThreadDetail> chain = new ArrayList<>();

        for (ThreadInfo info : deadlockedInfos) {
            if (info == null) continue;

            String stackTop = "Unknown";
            if (info.getStackTrace().length > 0) {
                stackTop = ThreadStackFrame.from(info.getStackTrace()[0]).toString();
            }

            Long ownerId = info.getLockOwnerId() >= 0 ? info.getLockOwnerId() : null;
            String lockName = info.getLockName() != null ? info.getLockName() : "Unknown Monitor";
            String waitingToAcquire =
                    lockName + (ownerId != null ? " (owned by thread " + ownerId + ")" : "");

            chain.add(
                    new DeadlockedThreadDetail(
                            info.getThreadId(),
                            info.getThreadName(),
                            info.getThreadState().name(),
                            waitingToAcquire,
                            ownerId,
                            info.getLockOwnerName(),
                            stackTop));
        }

        String threadNames =
                chain.stream()
                        .map(d -> "'" + d.threadName() + "' (ID " + d.threadId() + ")")
                        .collect(Collectors.joining(" and "));

        String recommendation =
                "Deadlock detected among threads "
                        + threadNames
                        + ". Inspect competing synchronization locks and enforce a consistent lock acquisition order.";

        return DeadlockReport.detected(chain, recommendation);
    }

    public List<BlockedThreadDetail> findBlockedThreads(long thresholdMs) throws IOException {
        ThreadMXBean threadMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.THREAD_MXBEAN_NAME, ThreadMXBean.class);

        boolean contentionMonitored = enableContentionMonitoringIfSupported(threadMXBean);

        long[] threadIds = threadMXBean.getAllThreadIds();
        if (threadIds == null) {
            return List.of();
        }

        List<BlockedThreadDetail> blockedList = new ArrayList<>();
        for (int i = 0; i < threadIds.length; i += THREAD_INFO_BATCH_SIZE) {
            int end = Math.min(threadIds.length, i + THREAD_INFO_BATCH_SIZE);
            long[] chunk = Arrays.copyOfRange(threadIds, i, end);
            // First read only state/metadata, avoiding full stacks for unrelated threads.
            ThreadInfo[] summaries = threadMXBean.getThreadInfo(chunk, 0);
            if (summaries == null) {
                continue;
            }
            long[] blockedIds =
                    Arrays.stream(summaries)
                            .filter(Objects::nonNull)
                            .filter(info -> info.getThreadState() == Thread.State.BLOCKED)
                            .mapToLong(ThreadInfo::getThreadId)
                            .toArray();
            if (blockedIds.length == 0) {
                continue;
            }
            ThreadInfo[] details = threadMXBean.getThreadInfo(blockedIds, true, true);
            if (details == null) {
                continue;
            }
            for (ThreadInfo info : details) {
                // Threads can exit or leave BLOCKED state between the two reads.
                if (info == null || info.getThreadState() != Thread.State.BLOCKED) {
                    continue;
                }

                // Without contention monitoring, getBlockedTime() always reports -1
                long blockedTime = info.getBlockedTime();
                Long blockedTimeMs = contentionMonitored && blockedTime >= 0 ? blockedTime : null;

                // When a threshold is requested, a thread whose blocked time is unknown
                // (contention monitoring unsupported or just enabled) cannot be confirmed to
                // meet it, so it is excluded rather than bypassing the filter.
                if (thresholdMs > 0 && (blockedTimeMs == null || blockedTimeMs < thresholdMs)) {
                    continue;
                }

                List<ThreadStackFrame> stackFrames =
                        Arrays.stream(info.getStackTrace()).map(ThreadStackFrame::from).toList();

                Long ownerId = info.getLockOwnerId() >= 0 ? info.getLockOwnerId() : null;

                blockedList.add(
                        new BlockedThreadDetail(
                                info.getThreadId(),
                                info.getThreadName(),
                                blockedTimeMs,
                                info.getBlockedCount(),
                                info.getLockName(),
                                ownerId,
                                info.getLockOwnerName(),
                                stackFrames));
            }
        }

        return blockedList;
    }

    @Override
    public void close() throws Exception {
        // Client itself holds no native resources; JmxConnectionManager manages the transport.
    }
}
