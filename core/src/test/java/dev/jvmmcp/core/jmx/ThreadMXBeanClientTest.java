package dev.jvmmcp.core.jmx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.jvmmcp.core.model.BlockedThreadDetail;
import dev.jvmmcp.core.model.DeadlockReport;
import dev.jvmmcp.core.model.ThreadDump;
import dev.jvmmcp.core.model.ThreadSummary;
import dev.jvmmcp.core.model.VirtualThreadSummary;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ThreadMXBeanClientTest {

    private JmxConnectionManager connectionManager;
    private ThreadMXBeanClient threadClient;

    @BeforeEach
    void setUp() {
        ThreadMXBean mxBean = ManagementFactory.getThreadMXBean();
        if (mxBean.isThreadContentionMonitoringSupported()) {
            mxBean.setThreadContentionMonitoringEnabled(true);
        }

        connectionManager = JmxConnectionManager.connectLocal();
        threadClient = new ThreadMXBeanClient(connectionManager.getMBeanServerConnection());
    }

    @AfterEach
    void tearDown() {
        ThreadMXBean mxBean = ManagementFactory.getThreadMXBean();
        if (mxBean.isThreadContentionMonitoringSupported()) {
            mxBean.setThreadContentionMonitoringEnabled(false);
        }

        if (connectionManager != null) {
            connectionManager.close();
        }
    }

    @Test
    @DisplayName("Constructor throws IllegalArgumentException when MBeanServerConnection is null")
    void shouldThrowWhenMbscIsNull() {
        assertThatThrownBy(() -> new ThreadMXBeanClient(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MBeanServerConnection cannot be null");
    }

    @Test
    @DisplayName("getThreadSummary should return accurate state counts for current JVM")
    void shouldExtractValidThreadSummary() throws IOException {
        long currentPid = ProcessHandle.current().pid();
        ThreadSummary summary = threadClient.getThreadSummary(currentPid);

        assertThat(summary).isNotNull();
        assertThat(summary.pid()).isEqualTo(currentPid);
        assertThat(summary.totalCount()).isPositive();
        assertThat(summary.runnableCount()).isPositive();
        assertThat(summary.peakCount()).isGreaterThanOrEqualTo(summary.totalCount());
    }

    @Test
    @DisplayName("getThreadSummary returns zero state counts when getAllThreadIds returns null")
    void shouldSummarizeWhenThreadIdsAreNull() throws Exception {
        MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
        ObjectName threading = new ObjectName(ManagementFactory.THREAD_MXBEAN_NAME);
        when(mbsc.isInstanceOf(any(), anyString())).thenReturn(true);
        when(mbsc.getAttribute(threading, "ThreadCount")).thenReturn(3);
        when(mbsc.getAttribute(threading, "DaemonThreadCount")).thenReturn(1);
        when(mbsc.getAttribute(threading, "PeakThreadCount")).thenReturn(4);
        when(mbsc.getAttribute(threading, "TotalStartedThreadCount")).thenReturn(9L);
        when(mbsc.getAttribute(threading, "AllThreadIds")).thenReturn(null);

        ThreadSummary summary = new ThreadMXBeanClient(mbsc).getThreadSummary(42L);

        assertThat(summary).isEqualTo(new ThreadSummary(42L, 3, 1, 4, 9L, 0, 0, 0, 0));
    }

    @Test
    @DisplayName("getThreadSummary does not inspect virtual threads by default")
    void shouldSkipVirtualThreadInspectionByDefault() throws Exception {
        VirtualThreadDumpReader reader = mock(VirtualThreadDumpReader.class);
        ThreadMXBeanClient client =
                new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), reader);

        client.getThreadSummary(42L);

        verifyNoInteractions(reader);
    }

    @Test
    @DisplayName("getThreadSummary skips virtual inspection for pre-Java 21 targets")
    void shouldSkipVirtualThreadInspectionForJava17() throws Exception {
        VirtualThreadDumpReader reader = mock(VirtualThreadDumpReader.class);
        ThreadMXBeanClient client =
                new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), reader);

        client.getThreadSummary(42L, true, "17");

        verifyNoInteractions(reader);
    }

    @Test
    @DisplayName("getThreadSummary skips virtual inspection when target version is unknown")
    void shouldSkipVirtualThreadInspectionForUnknownVersion() throws Exception {
        VirtualThreadDumpReader reader = mock(VirtualThreadDumpReader.class);
        ThreadMXBeanClient client =
                new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), reader);

        client.getThreadSummary(42L, true, null);

        verifyNoInteractions(reader);
    }

    @Test
    @DisplayName("getThreadSummary performs virtual inspection only when opted in on Java 21")
    void shouldInspectVirtualThreadsWhenOptedIn() throws Exception {
        VirtualThreadDumpReader reader = mock(VirtualThreadDumpReader.class);
        when(reader.readVirtualThreadSummary(any()))
                .thenReturn(Optional.of(new VirtualThreadSummary(3)));
        ThreadMXBeanClient client =
                new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), reader);

        ThreadSummary summary = client.getThreadSummary(42L, true, "21");

        assertThat(summary.virtualThreads()).isEqualTo(new VirtualThreadSummary(3));
    }

    @Test
    @DisplayName("getThreadDump returns an empty dump when the MXBean returns null")
    void shouldHandleNullThreadDump() throws Exception {
        ThreadMXBean mockBean = mock(ThreadMXBean.class);
        when(mockBean.dumpAllThreads(true, true)).thenReturn(null);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(ThreadMXBean.class)))
                    .thenReturn(mockBean);

            ThreadDump dump =
                    new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), null)
                            .getThreadDump(42L);

            assertThat(dump.pid()).isEqualTo(42L);
            assertThat(dump.timestamp()).isNotNull();
            assertThat(dump.totalCount()).isZero();
            assertThat(dump.threads()).isEmpty();
            assertThat(dump.virtualThreads()).isNull();
        }
    }

    @Test
    @DisplayName("getThreadDump should capture formatted thread stack frames")
    void shouldCaptureStructuredThreadDump() throws IOException {
        long currentPid = ProcessHandle.current().pid();
        ThreadDump dump = threadClient.getThreadDump(currentPid);

        assertThat(dump).isNotNull();
        assertThat(dump.pid()).isEqualTo(currentPid);
        assertThat(dump.threads()).isNotEmpty();

        boolean hasStackTrace = dump.threads().stream().anyMatch(t -> !t.stackTrace().isEmpty());
        assertThat(hasStackTrace).isTrue();
    }

    @Test
    @DisplayName(
            "getThreadDump marks virtualThreads as empty list when virtual thread reader returns zero threads")
    void shouldReturnEmptyVirtualThreadsWhenReaderReturnsZero() throws IOException {
        VirtualThreadDumpReader mockReader =
                org.mockito.Mockito.mock(VirtualThreadDumpReader.class);
        org.mockito.Mockito.when(mockReader.readVirtualThreads(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.of(List.of()));

        ThreadMXBeanClient client =
                new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), mockReader);
        ThreadDump dump = client.getThreadDump(42L, true, true, true, "21");

        assertThat(dump.virtualThreads()).isNotNull().isEmpty();
        assertThat(dump.threads()).isNotEmpty();
    }

    @Test
    @DisplayName(
            "getThreadDump marks virtualThreads as null when virtual thread reader returns empty or is unavailable")
    void shouldReturnNullVirtualThreadsWhenReaderUnavailable() throws IOException {
        VirtualThreadDumpReader mockReader =
                org.mockito.Mockito.mock(VirtualThreadDumpReader.class);
        org.mockito.Mockito.when(mockReader.readVirtualThreads(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.empty());

        ThreadMXBeanClient client =
                new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), mockReader);
        ThreadDump dump = client.getThreadDump(42L, true, true, true, "21");

        assertThat(dump.virtualThreads()).isNull();
        assertThat(dump.threads()).isNotEmpty();
    }

    @Test
    @DisplayName("detectDeadlocks returns NONE when deadlocked thread details are null or empty")
    void shouldHandleMissingDeadlockedThreadDetails() throws Exception {
        ThreadMXBean mockBean = mock(ThreadMXBean.class);
        long[] deadlockedIds = {11L, 12L};
        when(mockBean.findDeadlockedThreads()).thenReturn(deadlockedIds);
        when(mockBean.getThreadInfo(deadlockedIds, true, true))
                .thenReturn(null, new java.lang.management.ThreadInfo[0]);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(ThreadMXBean.class)))
                    .thenReturn(mockBean);

            assertThat(threadClient.detectDeadlocks()).isEqualTo(DeadlockReport.none());
            assertThat(threadClient.detectDeadlocks()).isEqualTo(DeadlockReport.none());
            org.mockito.Mockito.verify(mockBean, org.mockito.Mockito.times(2))
                    .getThreadInfo(deadlockedIds, true, true);
        }
    }

    @Test
    @DisplayName("detectDeadlocks should return NONE report when no threads are deadlocked")
    void shouldReportNoDeadlocksOnCleanJvm() throws IOException {
        DeadlockReport report = threadClient.detectDeadlocks();

        assertThat(report).isNotNull();
        assertThat(report.status()).isEqualTo("NONE");
        assertThat(report.deadlockCount()).isZero();
        assertThat(report.chain()).isEmpty();
    }

    @Test
    @DisplayName("findBlockedThreads detects threads waiting on intrinsic monitor locks")
    void shouldDetectBlockedThreads() throws Exception {
        Object lock = new Object();
        CountDownLatch lockAcquired = new CountDownLatch(1);
        AtomicBoolean keepHolding = new AtomicBoolean(true);

        Thread holdingThread =
                new Thread(
                        () -> {
                            synchronized (lock) {
                                lockAcquired.countDown();
                                while (keepHolding.get()) {
                                    try {
                                        Thread.sleep(20);
                                    } catch (InterruptedException ignored) {
                                        break;
                                    }
                                }
                            }
                        },
                        "holding-thread");

        Thread blockedThread =
                new Thread(
                        () -> {
                            try {
                                lockAcquired.await();
                            } catch (InterruptedException ignored) {
                            }
                            synchronized (lock) {
                                // Entered after release
                            }
                        },
                        "blocked-worker-thread");

        holdingThread.start();
        blockedThread.start();

        try {
            Awaitility.await()
                    .atMost(Duration.ofSeconds(5))
                    .pollInterval(Duration.ofMillis(20))
                    .until(() -> blockedThread.getState() == Thread.State.BLOCKED);

            List<BlockedThreadDetail> blockedList = threadClient.findBlockedThreads(0);

            assertThat(blockedList).isNotEmpty();
            BlockedThreadDetail detail =
                    blockedList.stream()
                            .filter(b -> "blocked-worker-thread".equals(b.threadName()))
                            .findFirst()
                            .orElse(null);

            assertThat(detail).isNotNull();
            assertThat(detail.lockOwnerName()).isEqualTo("holding-thread");
            assertThat(detail.lockOwnerId()).isEqualTo(holdingThread.threadId());
            assertThat(detail.stackTrace()).isNotEmpty();
        } finally {
            keepHolding.set(false);
            holdingThread.interrupt();
            holdingThread.join(2000);
            blockedThread.join(2000);
        }
    }

    @Test
    @DisplayName("getThreadSummary covers all thread states")
    void shouldReturnThreadSummaryWithAllStates() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Object lock = new Object();

        Thread timed =
                new Thread(
                        () -> {
                            try {
                                Thread.sleep(10000);
                            } catch (InterruptedException e) {
                            }
                        });
        timed.start();

        Thread waiting =
                new Thread(
                        () -> {
                            synchronized (lock) {
                                try {
                                    lock.wait();
                                } catch (InterruptedException e) {
                                }
                            }
                        });
        waiting.start();

        Thread owner =
                new Thread(
                        () -> {
                            synchronized (lock) {
                                latch.countDown();
                                try {
                                    Thread.sleep(10000);
                                } catch (InterruptedException e) {
                                }
                            }
                        });
        owner.start();

        latch.await();
        Thread blocked =
                new Thread(
                        () -> {
                            synchronized (lock) {
                                // blocks
                            }
                        });
        blocked.start();

        Thread.sleep(100);

        try {
            ThreadSummary summary = threadClient.getThreadSummary(0L);
            assertThat(summary.timedWaitingCount()).isGreaterThanOrEqualTo(1);
            assertThat(summary.waitingCount()).isGreaterThanOrEqualTo(1);
            assertThat(summary.blockedCount()).isGreaterThanOrEqualTo(1);
        } finally {
            timed.interrupt();
            waiting.interrupt();
            owner.interrupt();
            blocked.interrupt();
        }
    }

    @Test
    @DisplayName("detectDeadlocks handles null return gracefully")
    void shouldHandleNullDeadlockedThreads() throws Exception {
        java.lang.management.ThreadMXBean mockBean =
                org.mockito.Mockito.mock(java.lang.management.ThreadMXBean.class);
        org.mockito.Mockito.when(mockBean.findDeadlockedThreads()).thenReturn(null);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            org.mockito.ArgumentMatchers.any(),
                                            org.mockito.ArgumentMatchers.anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            DeadlockReport report = threadClient.detectDeadlocks();
            assertThat(report.status()).isEqualTo("NONE");
        }
    }

    @Test
    @DisplayName(
            "findBlockedThreads returns an empty list and keeps monitoring enabled when IDs are null")
    void shouldHandleNullBlockedThreadIds() throws Exception {
        ThreadMXBean mockBean = mock(ThreadMXBean.class);
        when(mockBean.isThreadContentionMonitoringSupported()).thenReturn(true);
        when(mockBean.isThreadContentionMonitoringEnabled()).thenReturn(false);
        when(mockBean.getAllThreadIds()).thenReturn(null);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(ThreadMXBean.class)))
                    .thenReturn(mockBean);

            assertThat(threadClient.findBlockedThreads(100)).isEmpty();
            org.mockito.Mockito.verify(mockBean).setThreadContentionMonitoringEnabled(true);
            org.mockito.Mockito.verify(mockBean, org.mockito.Mockito.never())
                    .setThreadContentionMonitoringEnabled(false);
        }
    }

    @Test
    @DisplayName("findBlockedThreads enables contention monitoring when supported")
    void shouldEnableContentionMonitoringWhenSupported() throws Exception {
        java.lang.management.ThreadMXBean mockBean =
                org.mockito.Mockito.mock(java.lang.management.ThreadMXBean.class);
        org.mockito.Mockito.when(mockBean.isThreadContentionMonitoringSupported()).thenReturn(true);
        org.mockito.Mockito.when(mockBean.isThreadContentionMonitoringEnabled()).thenReturn(false);
        org.mockito.Mockito.when(mockBean.getAllThreadIds()).thenReturn(new long[0]);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            org.mockito.ArgumentMatchers.any(),
                                            org.mockito.ArgumentMatchers.anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            assertThat(threadClient.findBlockedThreads(0)).isEmpty();
            org.mockito.Mockito.verify(mockBean).setThreadContentionMonitoringEnabled(true);
        }
    }

    @Test
    @DisplayName("findBlockedThreads reports unmonitored contention when monitoring is unsupported")
    void shouldReportUnmonitoredContentionWhenUnsupported() throws Exception {
        java.lang.management.ThreadMXBean mockBean =
                org.mockito.Mockito.mock(java.lang.management.ThreadMXBean.class);
        org.mockito.Mockito.when(mockBean.isThreadContentionMonitoringSupported())
                .thenReturn(false);

        java.lang.management.ThreadInfo blockedInfo =
                org.mockito.Mockito.mock(java.lang.management.ThreadInfo.class);
        org.mockito.Mockito.when(blockedInfo.getThreadState())
                .thenReturn(java.lang.Thread.State.BLOCKED);
        org.mockito.Mockito.when(blockedInfo.getBlockedTime()).thenReturn(-1L);
        org.mockito.Mockito.when(blockedInfo.getThreadId()).thenReturn(7L);
        org.mockito.Mockito.when(blockedInfo.getThreadName()).thenReturn("blocked-worker");
        org.mockito.Mockito.when(blockedInfo.getBlockedCount()).thenReturn(3L);
        org.mockito.Mockito.when(blockedInfo.getLockName()).thenReturn("lock@0x1");
        org.mockito.Mockito.when(blockedInfo.getLockOwnerId()).thenReturn(-1L);
        org.mockito.Mockito.when(blockedInfo.getLockOwnerName()).thenReturn(null);
        org.mockito.Mockito.when(blockedInfo.getStackTrace())
                .thenReturn(new java.lang.StackTraceElement[0]);
        org.mockito.Mockito.when(mockBean.getAllThreadIds()).thenReturn(new long[] {7});
        org.mockito.Mockito.when(mockBean.getThreadInfo(new long[] {7}, 0))
                .thenReturn(new java.lang.management.ThreadInfo[] {blockedInfo});
        org.mockito.Mockito.when(mockBean.getThreadInfo(new long[] {7}, true, true))
                .thenReturn(new java.lang.management.ThreadInfo[] {blockedInfo});

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            org.mockito.ArgumentMatchers.any(),
                                            org.mockito.ArgumentMatchers.anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            java.util.List<BlockedThreadDetail> blocked = threadClient.findBlockedThreads(0);

            assertThat(blocked).hasSize(1);
            assertThat(blocked.get(0).blockedTimeMs()).isNull();
            assertThat(blocked.get(0).blockedCount()).isEqualTo(3L);
            org.mockito.Mockito.verify(mockBean, org.mockito.Mockito.never())
                    .setThreadContentionMonitoringEnabled(true);
        }
    }

    @Test
    @DisplayName(
            "findBlockedThreads excludes threads with unknown blocked time when a threshold is"
                    + " requested, instead of bypassing the filter")
    void shouldExcludeUnknownBlockedTimeWhenThresholdRequested() throws Exception {
        java.lang.management.ThreadMXBean mockBean =
                org.mockito.Mockito.mock(java.lang.management.ThreadMXBean.class);
        // Monitoring unsupported -> blockedTimeMs will resolve to null for every thread.
        org.mockito.Mockito.when(mockBean.isThreadContentionMonitoringSupported())
                .thenReturn(false);

        java.lang.management.ThreadInfo blockedInfo =
                org.mockito.Mockito.mock(java.lang.management.ThreadInfo.class);
        org.mockito.Mockito.when(blockedInfo.getThreadState())
                .thenReturn(java.lang.Thread.State.BLOCKED);
        org.mockito.Mockito.when(blockedInfo.getBlockedTime()).thenReturn(-1L);
        org.mockito.Mockito.when(blockedInfo.getThreadId()).thenReturn(7L);
        org.mockito.Mockito.when(blockedInfo.getThreadName()).thenReturn("blocked-worker");
        org.mockito.Mockito.when(blockedInfo.getBlockedCount()).thenReturn(3L);
        org.mockito.Mockito.when(blockedInfo.getLockName()).thenReturn("lock@0x1");
        org.mockito.Mockito.when(blockedInfo.getLockOwnerId()).thenReturn(-1L);
        org.mockito.Mockito.when(blockedInfo.getLockOwnerName()).thenReturn(null);
        org.mockito.Mockito.when(blockedInfo.getStackTrace())
                .thenReturn(new java.lang.StackTraceElement[0]);
        org.mockito.Mockito.when(mockBean.getAllThreadIds()).thenReturn(new long[] {7});
        org.mockito.Mockito.when(mockBean.getThreadInfo(new long[] {7}, 0))
                .thenReturn(new java.lang.management.ThreadInfo[] {blockedInfo});
        org.mockito.Mockito.when(mockBean.getThreadInfo(new long[] {7}, true, true))
                .thenReturn(new java.lang.management.ThreadInfo[] {blockedInfo});

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            org.mockito.ArgumentMatchers.any(),
                                            org.mockito.ArgumentMatchers.anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            // A positive threshold cannot be confirmed against an unknown blocked time,
            // so the thread must be excluded rather than silently bypassing the filter.
            assertThat(threadClient.findBlockedThreads(5000)).isEmpty();
        }
    }

    @Test
    @DisplayName("findBlockedThreads enables contention monitoring on the live JVM when supported")
    void shouldEnableContentionMonitoringOnLiveJvm() throws Exception {
        java.lang.management.ThreadMXBean mxBean = ManagementFactory.getThreadMXBean();
        org.junit.jupiter.api.Assumptions.assumeTrue(
                mxBean.isThreadContentionMonitoringSupported());
        mxBean.setThreadContentionMonitoringEnabled(false);
        try {
            threadClient.findBlockedThreads(0);
            assertThat(mxBean.isThreadContentionMonitoringEnabled()).isTrue();
        } finally {
            mxBean.setThreadContentionMonitoringEnabled(false);
        }
    }

    @Test
    @DisplayName("getThreadDump includes CPU and user time when monitoring is supported")
    void shouldIncludeCpuTimesInThreadDump() throws Exception {
        java.lang.management.ThreadMXBean localBean = ManagementFactory.getThreadMXBean();
        long threadId = Thread.currentThread().threadId();
        java.lang.management.ThreadInfo threadInfo = localBean.getThreadInfo(threadId, 10);
        java.lang.management.ThreadMXBean mockBean = mock(java.lang.management.ThreadMXBean.class);
        when(mockBean.dumpAllThreads(true, true))
                .thenReturn(new java.lang.management.ThreadInfo[] {threadInfo});
        when(mockBean.isThreadCpuTimeSupported()).thenReturn(true);
        when(mockBean.isThreadCpuTimeEnabled()).thenReturn(false, true);
        when(mockBean.getThreadCpuTime(threadId)).thenReturn(125_000_000L);
        when(mockBean.getThreadUserTime(threadId)).thenReturn(100_000_000L);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            ThreadDump dump =
                    new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), null)
                            .getThreadDump(42L);

            assertThat(dump.threads()).hasSize(1);
            assertThat(dump.threads().get(0).cpuTimeNs()).isEqualTo(125_000_000L);
            assertThat(dump.threads().get(0).userTimeNs()).isEqualTo(100_000_000L);
            org.mockito.Mockito.verify(mockBean).setThreadCpuTimeEnabled(true);
            org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(mockBean);
            inOrder.verify(mockBean).getThreadUserTime(threadId);
            inOrder.verify(mockBean).getThreadCpuTime(threadId);
        }
    }

    @Test
    @DisplayName("getThreadDump leaves CPU times unavailable when monitoring is unsupported")
    void shouldLeaveCpuTimesUnavailableWhenUnsupported() throws Exception {
        java.lang.management.ThreadMXBean localBean = ManagementFactory.getThreadMXBean();
        java.lang.management.ThreadInfo threadInfo =
                localBean.getThreadInfo(Thread.currentThread().threadId(), 10);
        java.lang.management.ThreadMXBean mockBean = mock(java.lang.management.ThreadMXBean.class);
        when(mockBean.dumpAllThreads(true, true))
                .thenReturn(new java.lang.management.ThreadInfo[] {threadInfo});
        when(mockBean.isThreadCpuTimeSupported()).thenReturn(false);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            ThreadDump dump =
                    new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), null)
                            .getThreadDump(42L);

            assertThat(dump.threads()).hasSize(1);
            assertThat(dump.threads().get(0).cpuTimeNs()).isNull();
            assertThat(dump.threads().get(0).userTimeNs()).isNull();
            org.mockito.Mockito.verify(mockBean, org.mockito.Mockito.never())
                    .setThreadCpuTimeEnabled(true);
        }
    }

    @Test
    @DisplayName("getTopCpuThreads sorts by CPU time and applies the requested limit")
    void shouldReturnTopCpuThreadsInDescendingOrder() throws Exception {
        java.lang.management.ThreadMXBean localBean = ManagementFactory.getThreadMXBean();
        CountDownLatch workerReady = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        Thread worker =
                new Thread(
                        () -> {
                            workerReady.countDown();
                            try {
                                releaseWorker.await();
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        },
                        "cpu-order-worker");
        worker.start();
        try {
            assertThat(workerReady.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long currentThreadId = Thread.currentThread().threadId();
            long workerThreadId = worker.threadId();
            long[] threadIds = {currentThreadId, workerThreadId};
            java.lang.management.ThreadInfo[] threadInfos = localBean.getThreadInfo(threadIds, 10);

            java.lang.management.ThreadMXBean mockBean =
                    mock(java.lang.management.ThreadMXBean.class);
            when(mockBean.isThreadCpuTimeSupported()).thenReturn(true);
            when(mockBean.isThreadCpuTimeEnabled()).thenReturn(false, true);
            when(mockBean.getAllThreadIds()).thenReturn(threadIds);
            long[] topIds = {workerThreadId};
            when(mockBean.getThreadInfo(topIds, 10))
                    .thenReturn(new java.lang.management.ThreadInfo[] {threadInfos[1]});
            when(mockBean.getThreadCpuTime(currentThreadId)).thenReturn(50_000_000L);
            when(mockBean.getThreadCpuTime(workerThreadId)).thenReturn(250_000_000L);
            when(mockBean.getThreadUserTime(currentThreadId)).thenReturn(40_000_000L);
            when(mockBean.getThreadUserTime(workerThreadId)).thenReturn(200_000_000L);

            try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                    org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
                mfStatic.when(
                                () ->
                                        ManagementFactory.newPlatformMXBeanProxy(
                                                any(),
                                                anyString(),
                                                org.mockito.ArgumentMatchers.eq(
                                                        java.lang.management.ThreadMXBean.class)))
                        .thenReturn(mockBean);
                mfStatic.when(
                                () ->
                                        ManagementFactory.newPlatformMXBeanProxy(
                                                any(),
                                                anyString(),
                                                org.mockito.ArgumentMatchers.eq(
                                                        com.sun.management.ThreadMXBean.class)))
                        .thenThrow(new IllegalArgumentException("Standard thread MXBean only"));

                List<dev.jvmmcp.core.model.ThreadDetail> topThreads =
                        new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), null)
                                .getTopCpuThreads(42L, 1);

                assertThat(topThreads).hasSize(1);
                assertThat(topThreads.get(0).threadId()).isEqualTo(workerThreadId);
                assertThat(topThreads.get(0).cpuTimeNs()).isEqualTo(250_000_000L);
                assertThat(topThreads.get(0).userTimeNs()).isEqualTo(200_000_000L);
                org.mockito.Mockito.verify(mockBean).setThreadCpuTimeEnabled(true);
                org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(mockBean);
                inOrder.verify(mockBean).getThreadUserTime(currentThreadId);
                inOrder.verify(mockBean).getThreadCpuTime(currentThreadId);
                inOrder.verify(mockBean).getThreadInfo(topIds, 10);
            }
        } finally {
            releaseWorker.countDown();
            worker.join(2_000);
        }
    }

    @Test
    void shouldBatchCpuTimesAndFetchStacksOnlyForSelectedThreads() throws Exception {
        long currentId = Thread.currentThread().threadId();
        long exitedId = Long.MAX_VALUE - 1;
        long unavailableId = Long.MAX_VALUE - 2;
        long lowCpuId = Long.MAX_VALUE - 3;
        long[] threadIds = {currentId, unavailableId, exitedId, lowCpuId};
        long[] topIds = {exitedId, currentId};

        ThreadMXBean standardBean = mock(ThreadMXBean.class);
        var extendedBean = mock(com.sun.management.ThreadMXBean.class);
        when(standardBean.isThreadCpuTimeSupported()).thenReturn(true);
        when(standardBean.isThreadCpuTimeEnabled()).thenReturn(true);
        when(standardBean.getAllThreadIds()).thenReturn(threadIds);
        when(extendedBean.getThreadUserTime(threadIds)).thenReturn(new long[] {-1, -1, 80, 1});
        when(extendedBean.getThreadCpuTime(threadIds)).thenReturn(new long[] {50, -1, 90, 2});
        when(standardBean.getThreadInfo(topIds, 10))
                .thenReturn(
                        new java.lang.management.ThreadInfo[] {
                            null, ManagementFactory.getThreadMXBean().getThreadInfo(currentId, 10)
                        });

        try (org.mockito.MockedStatic<ManagementFactory> factory =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            factory.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(ThreadMXBean.class)))
                    .thenReturn(standardBean);
            factory.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    com.sun.management.ThreadMXBean.class)))
                    .thenReturn(extendedBean);

            var result = threadClient.getTopCpuThreads(42L, 2);

            assertThat(result)
                    .singleElement()
                    .satisfies(
                            detail -> {
                                assertThat(detail.threadId()).isEqualTo(currentId);
                                assertThat(detail.cpuTimeNs()).isEqualTo(50L);
                                assertThat(detail.userTimeNs()).isNull();
                                assertThat(detail.stackTrace()).isNotEmpty();
                            });
            var calls = org.mockito.Mockito.inOrder(extendedBean, standardBean);
            calls.verify(extendedBean).getThreadUserTime(threadIds);
            calls.verify(extendedBean).getThreadCpuTime(threadIds);
            calls.verify(standardBean).getThreadInfo(topIds, 10);
            org.mockito.Mockito.verify(standardBean, org.mockito.Mockito.never())
                    .getThreadInfo(threadIds, 10);
            org.mockito.Mockito.verify(standardBean, org.mockito.Mockito.never())
                    .getThreadCpuTime(org.mockito.ArgumentMatchers.anyLong());
            org.mockito.Mockito.verify(standardBean, org.mockito.Mockito.never())
                    .getThreadUserTime(org.mockito.ArgumentMatchers.anyLong());
        }
    }

    @Test
    @DisplayName("getTopCpuThreads falls back to per-thread reads when the batch arrays are short")
    void shouldFallBackWhenBatchCpuArraysDoNotMatchTheThreadIds() throws Exception {
        long currentId = Thread.currentThread().threadId();
        long[] threadIds = {currentId};

        ThreadMXBean standardBean = mock(ThreadMXBean.class);
        var extendedBean = mock(com.sun.management.ThreadMXBean.class);
        when(standardBean.isThreadCpuTimeSupported()).thenReturn(true);
        when(standardBean.isThreadCpuTimeEnabled()).thenReturn(true);
        when(standardBean.getAllThreadIds()).thenReturn(threadIds);
        when(extendedBean.getThreadUserTime(threadIds)).thenReturn(new long[0]);
        when(extendedBean.getThreadCpuTime(threadIds)).thenReturn(null);
        when(standardBean.getThreadUserTime(currentId)).thenReturn(40L);
        when(standardBean.getThreadCpuTime(currentId)).thenReturn(50L);
        when(standardBean.getThreadInfo(threadIds, 10))
                .thenReturn(
                        new java.lang.management.ThreadInfo[] {
                            ManagementFactory.getThreadMXBean().getThreadInfo(currentId, 10)
                        });

        try (org.mockito.MockedStatic<ManagementFactory> factory =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            factory.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(ThreadMXBean.class)))
                    .thenReturn(standardBean);
            factory.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    com.sun.management.ThreadMXBean.class)))
                    .thenReturn(extendedBean);

            var result = threadClient.getTopCpuThreads(42L, 1);

            assertThat(result)
                    .singleElement()
                    .satisfies(
                            detail -> {
                                assertThat(detail.threadId()).isEqualTo(currentId);
                                assertThat(detail.cpuTimeNs()).isEqualTo(50L);
                                assertThat(detail.userTimeNs()).isEqualTo(40L);
                            });
        }
    }

    @Test
    @DisplayName("getThreadSummary counts nothing for a chunk the target answers with null")
    void shouldSummarizeWhenThreadInfoChunkIsNull() throws Exception {
        ThreadMXBean standardBean = mock(ThreadMXBean.class);
        when(standardBean.getThreadCount()).thenReturn(2);
        when(standardBean.getAllThreadIds()).thenReturn(new long[] {1, 2});
        when(standardBean.getThreadInfo(new long[] {1, 2}, 0)).thenReturn(null);

        try (org.mockito.MockedStatic<ManagementFactory> factory =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            factory.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(ThreadMXBean.class)))
                    .thenReturn(standardBean);

            ThreadSummary summary = threadClient.getThreadSummary(42L);

            assertThat(summary.runnableCount()).isZero();
            assertThat(summary.blockedCount()).isZero();
            assertThat(summary.waitingCount()).isZero();
            assertThat(summary.timedWaitingCount()).isZero();
        }
    }

    @Test
    @DisplayName("getTopCpuThreads returns an empty list when CPU-time monitoring is unsupported")
    void shouldReturnNoTopCpuThreadsWhenMonitoringUnsupported() throws Exception {
        java.lang.management.ThreadMXBean mockBean = mock(java.lang.management.ThreadMXBean.class);
        when(mockBean.isThreadCpuTimeSupported()).thenReturn(false);

        try (org.mockito.MockedStatic<ManagementFactory> mfStatic =
                org.mockito.Mockito.mockStatic(ManagementFactory.class)) {
            mfStatic.when(
                            () ->
                                    ManagementFactory.newPlatformMXBeanProxy(
                                            any(),
                                            anyString(),
                                            org.mockito.ArgumentMatchers.eq(
                                                    java.lang.management.ThreadMXBean.class)))
                    .thenReturn(mockBean);

            List<dev.jvmmcp.core.model.ThreadDetail> topThreads =
                    new ThreadMXBeanClient(connectionManager.getMBeanServerConnection(), null)
                            .getTopCpuThreads(42L, 5);

            assertThat(topThreads).isEmpty();
            org.mockito.Mockito.verify(mockBean, org.mockito.Mockito.never()).getAllThreadIds();
            org.mockito.Mockito.verify(mockBean, org.mockito.Mockito.never())
                    .setThreadCpuTimeEnabled(true);
        }
    }

    @Test
    @DisplayName("getTopCpuThreads returns an empty list for a non-positive limit")
    void shouldReturnNoTopCpuThreadsForNonPositiveLimit() throws Exception {
        List<dev.jvmmcp.core.model.ThreadDetail> topThreads =
                threadClient.getTopCpuThreads(ProcessHandle.current().pid(), 0);

        assertThat(topThreads).isEmpty();
    }
}
