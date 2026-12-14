package dev.jvmmcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

import dev.jvmmcp.core.attach.AttachResult;
import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.jmx.ThreadMXBeanClient;
import dev.jvmmcp.core.model.BlockedThreadDetail;
import dev.jvmmcp.core.model.DeadlockReport;
import dev.jvmmcp.core.model.ThreadDump;
import dev.jvmmcp.core.model.ThreadStackFrame;
import dev.jvmmcp.core.model.ThreadSummary;
import dev.jvmmcp.core.util.SimpleJson;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import picocli.CommandLine;

@ExtendWith(MockitoExtension.class)
class ThreadsCommandTest {

    @Mock private JvmAttachService mockAttachService;

    @Test
    @DisplayName("threads command with --help should display options and return exit code 0")
    void shouldDisplayHelp() {
        CommandLine cmd = new CommandLine(new JvmMcp());
        int exitCode = cmd.execute("threads", "--help");

        assertThat(exitCode).isZero();
    }

    @Test
    @DisplayName("threads command with invalid or missing PID should return error exit code")
    void shouldFailOnMissingOrInvalidPid() {
        CommandLine cmd = new CommandLine(new JvmMcp());

        int noPidExit = cmd.execute("threads", "-d");
        int negativePidExit = cmd.execute("threads", "-d", "-1");
        int zeroPidExit = cmd.execute("threads", "-d", "0");

        assertThat(noPidExit).isNotZero();
        assertThat(negativePidExit).isEqualTo(1);
        assertThat(zeroPidExit).isEqualTo(1);
    }

    @Test
    @DisplayName("threads command should reject a negative --threshold-ms with exit code 1")
    void shouldRejectNegativeThreshold() {
        CommandLine cmd = new CommandLine(new JvmMcp());

        int exitCode = cmd.execute("threads", "1", "--threshold-ms", "-100");

        assertThat(exitCode).isEqualTo(1);
    }

    @Test
    @DisplayName("threads command with non-existent PID should return error exit code")
    void shouldFailGracefullyOnNonExistentPid() {
        when(mockAttachService.attach("999999999"))
                .thenReturn(AttachResult.processNotFound("999999999"));

        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = 999999999L;

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            Integer exitCode = command.call();

            assertThat(exitCode).isEqualTo(1);
            assertThat(err.toString()).contains("Process with PID 999999999 was not found");
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("threads command on attached PID should display summary and deadlock status")
    void shouldDisplayThreadSummaryAndDeadlocks() {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = targetPid;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("=".repeat(80));
            assertThat(output).contains("JVM THREAD DIAGNOSTICS FOR PID " + targetPid);
            assertThat(output).contains("Total Threads");
            assertThat(output).contains("RUNNABLE");
            assertThat(output).contains("DEADLOCK STATUS");
            assertThat(output).contains("No deadlocked threads detected.");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName(
            "threads command with deadlocksOnly flag should report deadlock status exclusively")
    void shouldReportDeadlocksExclusively() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = org.mockito.Mockito.mock(ThreadMXBeanClient.class);
        DeadlockReport report =
                new DeadlockReport(
                        "DETECTED",
                        1,
                        java.util.List.of(
                                new dev.jvmmcp.core.model.DeadlockedThreadDetail(
                                        1L,
                                        "Thread-1",
                                        "BLOCKED",
                                        "Lock-A",
                                        2L,
                                        "Thread-2",
                                        "Class.method(Class.java:10)")),
                        "Fix it");
        when(mockClient.detectDeadlocks()).thenReturn(report);

        ThreadsCommand command = org.mockito.Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.threadFlags.deadlocksOnly = true;
        doReturn(mockClient).when(command).createThreadMXBeanClient(any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("-".repeat(80));
            assertThat(output).contains("DEADLOCK STATUS: DETECTED");
            assertThat(output).contains("Deadlock Count : 1 threads involved");
            assertThat(output).contains("Recommendation : Fix it");
            assertThat(output).contains("THREAD ID");
            assertThat(output).contains("Thread-1");
            assertThat(output).contains("Lock-A");
            assertThat(output).contains("Class.method(Class.java:10)");
            assertThat(output).doesNotContain("JVM THREAD DIAGNOSTICS FOR PID");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command with dump flag should display thread dump")
    void shouldDisplayThreadDump() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = org.mockito.Mockito.mock(ThreadMXBeanClient.class);
        String parkedLock =
                "java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject@6f1c4a3";
        ThreadDump dump =
                new ThreadDump(
                        targetPid,
                        java.time.Instant.now(),
                        3,
                        java.util.List.of(
                                new dev.jvmmcp.core.model.ThreadDetail(
                                        2L,
                                        "Worker",
                                        "WAITING",
                                        null,
                                        null,
                                        null,
                                        0L,
                                        0L,
                                        0L,
                                        0L,
                                        false,
                                        false,
                                        java.util.List.of(
                                                new dev.jvmmcp.core.model.ThreadStackFrame(
                                                        "Class",
                                                        "method",
                                                        "Class.java",
                                                        10,
                                                        false))),
                                new dev.jvmmcp.core.model.ThreadDetail(
                                        3L,
                                        "Worker2",
                                        "WAITING",
                                        "Lock-B",
                                        3L,
                                        "Owner",
                                        0L,
                                        0L,
                                        0L,
                                        0L,
                                        false,
                                        false,
                                        java.util.List.of()),
                                new dev.jvmmcp.core.model.ThreadDetail(
                                        4L,
                                        "Parked",
                                        "WAITING",
                                        parkedLock,
                                        null,
                                        null,
                                        0L,
                                        0L,
                                        0L,
                                        0L,
                                        false,
                                        false,
                                        java.util.List.of(
                                                new dev.jvmmcp.core.model.ThreadStackFrame(
                                                        "java.lang.Object",
                                                        "wait",
                                                        "Object.java",
                                                        480,
                                                        true)))));
        when(mockClient.getThreadDump(targetPid)).thenReturn(dump);

        ThreadsCommand command = org.mockito.Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.threadFlags.dump = true;
        org.mockito.Mockito.doReturn(mockClient)
                .when(command)
                .createThreadMXBeanClient(org.mockito.ArgumentMatchers.any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("=".repeat(80));
            assertThat(output).contains("THREAD DUMP FOR PID " + targetPid);
            assertThat(output).contains("\"Worker\" #2 [WAITING]");
            assertThat(output).contains("at Class.method(Class.java:10)");
            assertThat(output).contains("waiting on Lock-B held by Owner (ID 3)");

            String ownedLockBlock = dumpBlock(output, "\"Worker2\" #3 [WAITING]");
            assertThat(ownedLockBlock).contains("waiting on Lock-B held by Owner (ID 3)");

            String parkedBlock = dumpBlock(output, "\"Parked\" #4 [WAITING]");
            assertThat(parkedBlock).contains("waiting on");
            assertThat(parkedBlock).contains(parkedLock);
            assertThat(parkedBlock).doesNotContain("held by null");
            assertThat(parkedBlock).doesNotContain("ID null");
            assertThat(parkedBlock).doesNotContain("null");

            String noLockBlock = dumpBlock(output, "\"Worker\" #2 [WAITING]");
            assertThat(noLockBlock).contains("at Class.method(Class.java:10)");
            assertThat(noLockBlock).doesNotContain("waiting on");
            assertThat(noLockBlock).doesNotContain("held by");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command on attached remote PID should attempt connect")
    void shouldAttemptRemoteConnectOnRemoteVm() throws Exception {
        long targetPid = 100L;
        com.sun.tools.attach.VirtualMachine mockVm =
                org.mockito.Mockito.mock(com.sun.tools.attach.VirtualMachine.class);
        java.util.Properties props = new java.util.Properties();
        props.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi:///jndi/rmi://localhost:9000/jmxrmi");
        when(mockVm.getAgentProperties()).thenReturn(props);
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), mockVm));

        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = targetPid;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();
            assertThat(exitCode).isEqualTo(1);
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command with blockedOnly flag should list blocked threads")
    void shouldListBlockedThreads() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = org.mockito.Mockito.mock(ThreadMXBeanClient.class);
        java.util.List<dev.jvmmcp.core.model.BlockedThreadDetail> blocked =
                java.util.List.of(
                        new dev.jvmmcp.core.model.BlockedThreadDetail(
                                4L,
                                "BlockedThread",
                                0L,
                                0L,
                                "Lock-C",
                                5L,
                                "OtherOwner",
                                java.util.List.of(
                                        new dev.jvmmcp.core.model.ThreadStackFrame(
                                                "Class", "method", "Class.java", 20, false))),
                        new dev.jvmmcp.core.model.BlockedThreadDetail(
                                5L,
                                "BlockedThread2",
                                null,
                                0L,
                                "Lock-D",
                                null,
                                null,
                                java.util.List.of()));
        when(mockClient.findBlockedThreads(0)).thenReturn(blocked);

        ThreadsCommand command = org.mockito.Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.threadFlags.blockedOnly = true;
        org.mockito.Mockito.doReturn(mockClient)
                .when(command)
                .createThreadMXBeanClient(org.mockito.ArgumentMatchers.any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("=".repeat(80));
            assertThat(output).contains("BLOCKED THREADS FOR PID " + targetPid + " (2 found)");
            assertThat(output).contains("Thread #4 [BlockedThread]");
            assertThat(output).contains("Waiting on lock: Lock-C (Held by: OtherOwner [ID 5])");
            assertThat(output).contains("Blocked: 0 ms (count: 0)");
            assertThat(output).contains("Waiting on lock: Lock-D (Held by: None)");
            assertThat(output).contains("Blocked: Contention timing not monitored (count: 0)");
            assertThat(output).contains("at Class.method(Class.java:20)");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command should catch unexpected JMX query failures")
    void shouldCatchJmxQueryFailure() {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenThrow(new RuntimeException("JMX query failure"));

        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = targetPid;

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            Integer exitCode = command.call();

            assertThat(exitCode).isEqualTo(1);
            assertThat(err.toString()).contains("JMX query failure");
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("Default constructor should initialize properly")
    void shouldInitializeWithDefaultConstructor() {
        ThreadsCommand command = new ThreadsCommand();
        assertThat(command).isNotNull();
    }

    @Test
    @DisplayName("detaches VirtualMachine when JMX connection fails")
    void shouldDetachWhenJmxConnectFails() throws Exception {
        long targetPid = 999999L;
        MemoryCommandTest.StubVirtualMachine mockVm =
                new MemoryCommandTest.StubVirtualMachine(false);
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), mockVm));

        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = targetPid;

        int exitCode = command.call();
        assertThat(exitCode).isEqualTo(1);
        org.mockito.Mockito.verify(mockAttachService).detach(mockVm);
    }

    @Test
    @DisplayName("threads command with threshold-ms flag should filter blocked threads")
    void shouldFilterBlockedThreadsByThreshold() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        List<BlockedThreadDetail> blocked =
                List.of(
                        new BlockedThreadDetail(
                                4L,
                                "BlockedThread1",
                                500L,
                                0L,
                                "Lock-A",
                                5L,
                                "Owner1",
                                List.of(
                                        new ThreadStackFrame(
                                                "ClassA", "methodA", "ClassA.java", 10, false))),
                        new BlockedThreadDetail(
                                5L,
                                "BlockedThread2",
                                200L,
                                0L,
                                "Lock-B",
                                6L,
                                "Owner2",
                                List.of(
                                        new ThreadStackFrame(
                                                "ClassB", "methodB", "ClassB.java", 20, false))));

        Mockito.lenient()
                .when(mockClient.findBlockedThreads(300))
                .thenReturn(
                        blocked.stream().filter(thread -> thread.blockedTimeMs() >= 300).toList());

        ThreadsCommand command = Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.threadFlags = new ThreadFlags();
        command.threadFlags.blockedOnly = true;
        command.threshold = 300L;
        org.mockito.Mockito.doReturn(mockClient)
                .when(command)
                .createThreadMXBeanClient(org.mockito.ArgumentMatchers.any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            int exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("BLOCKED THREADS FOR PID " + targetPid + " (1 found)");
            assertThat(output).contains("Thread #4 [BlockedThread1]");
            assertThat(output).contains("Blocked: 500 ms");
            assertThat(output).doesNotContain("Thread #5 [BlockedThread2]");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command displays virtual thread counts in summary when available")
    void shouldDisplayVirtualThreadCountInSummary() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = org.mockito.Mockito.mock(ThreadMXBeanClient.class);
        dev.jvmmcp.core.model.ThreadSummary summary =
                new dev.jvmmcp.core.model.ThreadSummary(
                        targetPid,
                        10,
                        2,
                        12,
                        50L,
                        5,
                        0,
                        3,
                        2,
                        new dev.jvmmcp.core.model.VirtualThreadSummary(42));
        when(mockClient.getThreadSummary(targetPid)).thenReturn(summary);
        when(mockClient.detectDeadlocks()).thenReturn(DeadlockReport.none());

        ThreadsCommand command = org.mockito.Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        org.mockito.Mockito.doReturn(mockClient)
                .when(command)
                .createThreadMXBeanClient(org.mockito.ArgumentMatchers.any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("Virtual Threads: 42");
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command should return early when no flags are specified")
    void shouldReturnEarlyWhenNoFlagsSpecified() {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = targetPid;
        command.threadFlags = new ThreadFlags();

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));
            int exitCode = command.call();

            assertThat(exitCode).isEqualTo(0);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PrintStream originalOut = System.out;
            try {
                System.setOut(new PrintStream(out));
                exitCode = command.call();

                assertThat(exitCode).isZero();
                String output = out.toString();
                assertThat(output).contains("=".repeat(80));
                assertThat(output).contains("JVM THREAD DIAGNOSTICS FOR PID " + targetPid);
                assertThat(output).contains("Total Threads");
                assertThat(output).contains("RUNNABLE");
                assertThat(output).contains("DEADLOCK STATUS");
                assertThat(output).contains("No deadlocked threads detected.");
            } finally {
                System.setOut(originalOut);
            }
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("threads command displays virtual thread dump section when present")
    void shouldDisplayVirtualThreadDumpSection() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = org.mockito.Mockito.mock(ThreadMXBeanClient.class);
        ThreadDump dump =
                new ThreadDump(
                        targetPid,
                        java.time.Instant.now(),
                        1,
                        java.util.List.of(
                                new dev.jvmmcp.core.model.ThreadDetail(
                                        1L,
                                        "main",
                                        "RUNNABLE",
                                        null,
                                        null,
                                        null,
                                        0L,
                                        0L,
                                        0L,
                                        0L,
                                        false,
                                        false,
                                        java.util.List.of())),
                        java.util.List.of(
                                new dev.jvmmcp.core.model.ThreadDetail(
                                        99L,
                                        "vthread-test",
                                        "VIRTUAL",
                                        null,
                                        null,
                                        null,
                                        0L,
                                        0L,
                                        0L,
                                        0L,
                                        false,
                                        false,
                                        java.util.List.of(
                                                new dev.jvmmcp.core.model.ThreadStackFrame(
                                                        "pkg.Task",
                                                        "run",
                                                        "Task.java",
                                                        15,
                                                        false)))));
        String targetVersion = System.getProperty("java.specification.version");
        when(mockClient.getThreadDump(targetPid, true, true, true, targetVersion)).thenReturn(dump);

        ThreadsCommand command = org.mockito.Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.threadFlags.dump = true;
        command.includeVirtualThreads = true;
        org.mockito.Mockito.doReturn(mockClient)
                .when(command)
                .createThreadMXBeanClient(org.mockito.ArgumentMatchers.any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            Integer exitCode = command.call();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("VIRTUAL THREADS (1 found)");
            assertThat(output).contains("\"vthread-test\" #99 [VIRTUAL]");
            assertThat(output).contains("at pkg.Task.run(Task.java:15)");
            org.mockito.Mockito.verify(mockClient)
                    .getThreadDump(targetPid, true, true, true, targetVersion);
            org.mockito.Mockito.verify(mockClient, org.mockito.Mockito.never())
                    .getThreadDump(targetPid);
        } finally {
            System.setOut(originalOut);
        }
    }

    private static String dumpBlock(String output, String threadHeader) {
        int start = output.indexOf(threadHeader);
        assertThat(start).as("thread header '%s' present in dump", threadHeader).isNotNegative();
        String blankLine = System.lineSeparator() + System.lineSeparator();
        int end = output.indexOf(blankLine, start);
        return end < 0 ? output.substring(start) : output.substring(start, end);
    }

    @Test
    @DisplayName("threads command should output only a JSON summary with --json")
    void shouldOutputJsonThreadSummary() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));
        ThreadMXBeanClient mockClient = org.mockito.Mockito.mock(ThreadMXBeanClient.class);
        ThreadSummary summary = new ThreadSummary(targetPid, 10, 2, 12, 50L, 5, 0, 3, 2);
        when(mockClient.getThreadSummary(targetPid)).thenReturn(summary);

        ThreadsCommand command = org.mockito.Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.json = true;

        org.mockito.Mockito.doReturn(mockClient)
                .when(command)
                .createThreadMXBeanClient(org.mockito.ArgumentMatchers.any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            assertThat(command.call()).isZero();
            String output = out.toString().trim();
            assertThat(SimpleJson.parse(output)).isInstanceOf(java.util.Map.class);
            assertThat(output)
                    .contains("\"pid\":100")
                    .doesNotContain("JVM THREAD DIAGNOSTICS", "DEADLOCK STATUS", "====");
            org.mockito.Mockito.verify(mockClient, org.mockito.Mockito.never()).detectDeadlocks();
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    @DisplayName("threads command with --top-cpu displays the highest cumulative CPU consumers")
    void shouldDisplayTopCpuThreads() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        dev.jvmmcp.core.model.ThreadDetail cpuThread =
                new dev.jvmmcp.core.model.ThreadDetail(
                        7L,
                        "hot-worker",
                        "RUNNABLE",
                        null,
                        null,
                        null,
                        0L,
                        0L,
                        0L,
                        0L,
                        false,
                        false,
                        List.of(),
                        250_000_000L,
                        200_000_000L);
        when(mockClient.getTopCpuThreads(targetPid, 5)).thenReturn(List.of(cpuThread));

        ThreadsCommand command = Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.threadFlags.topCpu = true;
        doReturn(mockClient).when(command).createThreadMXBeanClient(any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(out));
            assertThat(command.call()).isZero();

            String output = out.toString();
            assertThat(output)
                    .contains("TOP CPU THREADS FOR PID " + targetPid)
                    .contains("hot-worker")
                    .contains("250.000")
                    .contains("200.000")
                    .doesNotContain("JVM THREAD DIAGNOSTICS", "DEADLOCK STATUS");
            Mockito.verify(mockClient).getTopCpuThreads(targetPid, 5);
        } finally {
            System.setOut(originalOut);
        }
    }

    @Test
    void shouldOutputDeadlockReportAsJsonWithDeadlocksFlag() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        when(mockClient.detectDeadlocks()).thenReturn(DeadlockReport.none());

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threadFlags.deadlocksOnly = true;

        String output = executeJsonCommand(command);

        assertThat(SimpleJson.parse(output)).isInstanceOf(java.util.Map.class);
        assertThat(output).contains("\"status\":\"NONE\"");
        Mockito.verify(mockClient).detectDeadlocks();
    }

    @Test
    void shouldOutputThreadDumpAsJsonWithDumpFlag() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        dev.jvmmcp.core.model.ThreadDetail thread =
                new dev.jvmmcp.core.model.ThreadDetail(
                        7L,
                        "dump-worker",
                        "WAITING",
                        null,
                        null,
                        null,
                        0L,
                        0L,
                        0L,
                        0L,
                        false,
                        false,
                        List.of());

        ThreadDump dump =
                new ThreadDump(
                        targetPid,
                        java.time.Instant.parse("2026-10-31T00:00:00Z"),
                        1,
                        List.of(thread));

        when(mockClient.getThreadDump(targetPid)).thenReturn(dump);

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threadFlags.dump = true;

        String output = executeJsonCommand(command);

        assertThat(SimpleJson.parse(output)).isInstanceOf(java.util.Map.class);
        assertThat(output).contains("\"totalCount\":1").contains("\"threadName\":\"dump-worker\"");
        Mockito.verify(mockClient).getThreadDump(targetPid);
    }

    @Test
    void shouldOutputTopCpuThreadsAsJsonWithTopCpuFlag() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        dev.jvmmcp.core.model.ThreadDetail thread =
                new dev.jvmmcp.core.model.ThreadDetail(
                        7L,
                        "cpu-worker",
                        "RUNNABLE",
                        null,
                        null,
                        null,
                        0L,
                        0L,
                        0L,
                        0L,
                        false,
                        false,
                        List.of(),
                        250_000_000L,
                        200_000_000L);

        when(mockClient.getTopCpuThreads(targetPid, 5)).thenReturn(List.of(thread));

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threadFlags.topCpu = true;

        String output = executeJsonCommand(command);

        assertThat(SimpleJson.parse(output)).isInstanceOf(java.util.List.class);
        assertThat(output)
                .contains("\"threadName\":\"cpu-worker\"")
                .contains("\"cpuTimeNs\":250000000");
        Mockito.verify(mockClient).getTopCpuThreads(targetPid, 5);
    }

    @Test
    void shouldOutputBlockedThreadsAsJsonWithBlockedFlag() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        BlockedThreadDetail blocked =
                new BlockedThreadDetail(
                        4L, "blocked-worker", 250L, 2L, "Lock-A", 5L, "owner", List.of());

        when(mockClient.findBlockedThreads(0)).thenReturn(List.of(blocked));

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threadFlags.blockedOnly = true;

        String output = executeJsonCommand(command);

        assertThat(SimpleJson.parse(output)).isInstanceOf(java.util.List.class);
        assertThat(output)
                .contains("\"threadName\":\"blocked-worker\"")
                .contains("\"lockName\":\"Lock-A\"");
        Mockito.verify(mockClient).findBlockedThreads(0);
    }

    @Test
    void shouldOutputBlockedThreadsAsJsonWithThreshold() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        BlockedThreadDetail blocked =
                new BlockedThreadDetail(
                        4L, "threshold-worker", 500L, 2L, "Lock-B", 6L, "owner", List.of());

        when(mockClient.findBlockedThreads(300)).thenReturn(List.of(blocked));

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threshold = 300L;

        String output = executeJsonCommand(command);

        assertThat(SimpleJson.parse(output)).isInstanceOf(java.util.List.class);
        assertThat(output).contains("\"threadName\":\"threshold-worker\"");
        Mockito.verify(mockClient).findBlockedThreads(300);
    }

    @Test
    void shouldIncludeBothReportsWhenDumpAndThresholdAreRequestedAsJson() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        ThreadDump dump =
                new ThreadDump(
                        targetPid,
                        java.time.Instant.parse("2026-10-31T00:00:00Z"),
                        0,
                        List.of(),
                        List.of());
        when(mockClient.findBlockedThreads(500)).thenReturn(List.of());
        when(mockClient.getThreadDump(targetPid)).thenReturn(dump);

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threadFlags.dump = true;
        command.threshold = 500L;

        Object output = SimpleJson.parse(executeJsonCommand(command));

        assertThat(output)
                .isEqualTo(
                        java.util.Map.of(
                                "blockedThreads",
                                List.of(),
                                "threadDump",
                                SimpleJson.parse(SimpleJson.toJson(dump))));
        Mockito.verify(mockClient).findBlockedThreads(500);
        Mockito.verify(mockClient).getThreadDump(targetPid);
    }

    @Test
    void shouldForwardVirtualThreadDumpOptInForJson() throws Exception {
        long targetPid = 100L;
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        ThreadDump dump =
                new ThreadDump(
                        targetPid,
                        java.time.Instant.parse("2026-10-31T00:00:00Z"),
                        0,
                        List.of(),
                        List.of(
                                new dev.jvmmcp.core.model.ThreadDetail(
                                        9L,
                                        "vthread-json",
                                        "VIRTUAL",
                                        null,
                                        null,
                                        null,
                                        0L,
                                        0L,
                                        0L,
                                        0L,
                                        false,
                                        false,
                                        java.util.List.of())));
        when(mockClient.getThreadDump(
                        Mockito.eq(targetPid),
                        Mockito.eq(true),
                        Mockito.eq(true),
                        Mockito.eq(true),
                        Mockito.any()))
                .thenReturn(dump);

        ThreadsCommand command = newJsonCommand(targetPid, mockClient);
        command.threadFlags.dump = true;
        command.includeVirtualThreads = true;

        String output = executeJsonCommand(command);

        assertThat(output).contains("virtualThreads").contains("vthread-json");
        Mockito.verify(mockClient)
                .getThreadDump(
                        Mockito.eq(targetPid),
                        Mockito.eq(true),
                        Mockito.eq(true),
                        Mockito.eq(true),
                        Mockito.eq(System.getProperty("java.specification.version")));
        Mockito.verify(mockClient, Mockito.never()).getThreadDump(targetPid);
    }

    private ThreadsCommand newJsonCommand(long targetPid, ThreadMXBeanClient mockClient) {
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadsCommand command = Mockito.spy(new ThreadsCommand(mockAttachService));
        command.pid = targetPid;
        command.json = true;

        doReturn(mockClient).when(command).createThreadMXBeanClient(any());

        return command;
    }

    private String executeJsonCommand(ThreadsCommand command) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;

        try {
            System.setOut(new PrintStream(out));
            assertThat(command.call()).isZero();
        } finally {
            System.setOut(originalOut);
        }

        return out.toString().trim();
    }

    @Test
    @DisplayName("threads command reports a missing jdk.attach module instead of crashing")
    void shouldReportMissingAttachModule() {
        when(mockAttachService.attach("4242"))
                .thenThrow(new NoClassDefFoundError("com/sun/tools/attach/VirtualMachine"));
        ThreadsCommand command = new ThreadsCommand(mockAttachService);
        command.pid = 4242L;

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

    @Test
    @DisplayName("an explicit --threshold-ms 0 lists blocked threads, not the summary")
    void shouldListBlockedThreadsForExplicitZeroThreshold() throws Exception {
        long targetPid = 100L;
        when(mockAttachService.attach(String.valueOf(targetPid)))
                .thenReturn(AttachResult.success(String.valueOf(targetPid), null));

        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        BlockedThreadDetail blocked =
                new BlockedThreadDetail(7L, "waiter", 0L, 1L, "Lock-Z", null, null, List.of());
        when(mockClient.findBlockedThreads(0)).thenReturn(List.of(blocked));

        ThreadsCommand command =
                new ThreadsCommand(mockAttachService) {
                    @Override
                    protected ThreadMXBeanClient createThreadMXBeanClient(
                            dev.jvmmcp.core.jmx.JmxConnectionManager jmxManager) {
                        return mockClient;
                    }
                };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        try {
            System.setOut(new PrintStream(out));
            System.setErr(new PrintStream(err));
            int exitCode = new CommandLine(command).execute("100", "--threshold-ms", "0");
            assertThat(err.toString()).isEmpty();

            assertThat(exitCode).isZero();
            String output = out.toString();
            assertThat(output).contains("BLOCKED THREADS FOR PID 100 (1 found)");
            assertThat(output).contains("Thread #7 [waiter]");
            assertThat(output).doesNotContain("JVM THREAD DIAGNOSTICS FOR PID");
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    @Test
    @DisplayName("--threshold-ms with --deadlocks or --top-cpu is refused, not dropped")
    void shouldRejectThresholdWithExclusiveFlags() throws Exception {
        // Lenient: the fixed command refuses the combination before it attaches, so these
        // stubs only describe what the old command did (it attached and dropped the flag).
        Mockito.lenient()
                .when(mockAttachService.attach("100"))
                .thenReturn(AttachResult.success("100", null));
        ThreadMXBeanClient mockClient = Mockito.mock(ThreadMXBeanClient.class);
        Mockito.lenient()
                .when(mockClient.detectDeadlocks())
                .thenReturn(new DeadlockReport("NONE", 0, List.of(), "Nothing to do"));

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(err));

            int deadlocksExit =
                    new CommandLine(
                                    new ThreadsCommand(mockAttachService) {
                                        @Override
                                        protected ThreadMXBeanClient createThreadMXBeanClient(
                                                dev.jvmmcp.core.jmx.JmxConnectionManager
                                                        jmxManager) {
                                            return mockClient;
                                        }
                                    })
                            .execute("100", "--deadlocks", "--threshold-ms", "500");
            int topCpuExit =
                    new CommandLine(
                                    new ThreadsCommand(mockAttachService) {
                                        @Override
                                        protected ThreadMXBeanClient createThreadMXBeanClient(
                                                dev.jvmmcp.core.jmx.JmxConnectionManager
                                                        jmxManager) {
                                            return mockClient;
                                        }
                                    })
                            .execute("100", "--top-cpu", "--threshold-ms", "500");

            assertThat(deadlocksExit).isEqualTo(1);
            assertThat(topCpuExit).isEqualTo(1);
            assertThat(err.toString())
                    .contains("--threshold-ms cannot be combined with --deadlocks or --top-cpu");
        } finally {
            System.setErr(originalErr);
        }
    }
}
