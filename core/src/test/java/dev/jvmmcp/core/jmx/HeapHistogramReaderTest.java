package dev.jvmmcp.core.jmx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.jvmmcp.core.model.HeapHistogram;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class HeapHistogramReaderTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldPreferAttachWithoutInvokingJmx(boolean liveOnly) throws Exception {
        FakeVirtualMachine vm = new FakeVirtualMachine();
        MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
        HeapHistogram histogram =
                new HeapHistogramReader().readHistogram(vm, mbsc, 123L, 2, liveOnly);
        assertThat(histogram.topClasses()).hasSize(2);
        assertThat(histogram.pid()).isEqualTo(123L);
        assertThat(histogram.liveOnly()).isEqualTo(liveOnly);
        assertThat(vm.lastCommand)
                .isEqualTo(liveOnly ? "GC.class_histogram" : "GC.class_histogram -all");
        verifyNoInteractions(mbsc);
    }

    @Test
    void shouldDefaultCombinedReaderToLiveOnly() throws Exception {
        FakeVirtualMachine vm = new FakeVirtualMachine();
        assertThat(new HeapHistogramReader().readHistogram(vm, null, 123L, 2).liveOnly()).isTrue();
        assertThat(vm.lastCommand).isEqualTo("GC.class_histogram");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldUseJmxWhenVmIsAbsentOrHasNoExecuteJCmd(boolean liveOnly) throws Exception {
        for (com.sun.tools.attach.VirtualMachine vm :
                new com.sun.tools.attach.VirtualMachine[] {
                    null, new NoExecuteJCmdVirtualMachine()
                }) {
            MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
            when(mbsc.invoke(any(ObjectName.class), eq("gcClassHistogram"), any(), any()))
                    .thenReturn(SAMPLE_HISTOGRAM);
            HeapHistogram histogram =
                    new HeapHistogramReader().readHistogram(vm, mbsc, 123L, 2, liveOnly);
            assertThat(histogram.topClasses()).hasSize(2);
            assertThat(histogram.liveOnly()).isEqualTo(liveOnly);
            org.mockito.ArgumentCaptor<Object[]> arguments =
                    org.mockito.ArgumentCaptor.forClass(Object[].class);
            verify(mbsc)
                    .invoke(
                            eq(new ObjectName("com.sun.management:type=DiagnosticCommand")),
                            eq("gcClassHistogram"),
                            arguments.capture(),
                            eq(new String[] {String[].class.getName()}));
            assertThat((String[]) arguments.getValue()[0])
                    .containsExactly(liveOnly ? new String[0] : new String[] {"-all"});
        }
    }

    @Test
    void shouldFallBackOnReflectiveAccessFailures() throws Exception {
        for (Exception failure :
                new Exception[] {
                    new IllegalAccessException("blocked"),
                    new java.lang.reflect.InaccessibleObjectException("blocked"),
                    new java.lang.reflect.InvocationTargetException(
                            new java.io.IOException("command failed"))
                }) {
            HeapHistogramReader reader = spy(new HeapHistogramReader());
            FakeVirtualMachine vm = new FakeVirtualMachine();
            MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
            doThrow(failure).when(reader).readHistogram(vm, 123L, 2, false);
            when(mbsc.invoke(any(ObjectName.class), eq("gcClassHistogram"), any(), any()))
                    .thenReturn(SAMPLE_HISTOGRAM);
            assertThat(reader.readHistogram(vm, mbsc, 123L, 2, false).topClasses()).hasSize(2);
        }
    }

    @Test
    void shouldFallBackToJmxWhenExecuteJCmdInvocationFails() throws Exception {
        ThrowingVirtualMachine vm = new ThrowingVirtualMachine(new java.io.IOException("rejected"));
        MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
        when(mbsc.invoke(any(ObjectName.class), eq("gcClassHistogram"), any(), any()))
                .thenReturn(SAMPLE_HISTOGRAM);

        HeapHistogram histogram = new HeapHistogramReader().readHistogram(vm, mbsc, 123L, 2, true);

        assertThat(histogram.topClasses()).hasSize(2);
        assertThat(histogram.liveOnly()).isTrue();
        verify(mbsc)
                .invoke(
                        eq(new ObjectName("com.sun.management:type=DiagnosticCommand")),
                        eq("gcClassHistogram"),
                        any(),
                        eq(new String[] {String[].class.getName()}));
    }

    @Test
    void shouldPropagateInterruptedExceptionWithoutFallingBackToJmx() throws Exception {
        HeapHistogramReader reader = spy(new HeapHistogramReader());
        FakeVirtualMachine vm = new FakeVirtualMachine();
        MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
        InterruptedException failure = new InterruptedException("cancelled");
        doThrow(failure).when(reader).readHistogram(vm, 123L, 2, false);
        assertThatThrownBy(() -> reader.readHistogram(vm, mbsc, 123L, 2, false)).isSameAs(failure);
        verifyNoInteractions(mbsc);
    }

    @Test
    void shouldUnwrapInterruptedCauseFromInvocationTargetException() throws Exception {
        ThrowingVirtualMachine vm =
                new ThrowingVirtualMachine(new InterruptedException("attach interrupted"));
        MBeanServerConnection mbsc = mock(MBeanServerConnection.class);

        assertThatThrownBy(() -> new HeapHistogramReader().readHistogram(vm, mbsc, 123L, 2, false))
                .isInstanceOf(InterruptedException.class)
                .hasMessageContaining("attach interrupted");
        verifyNoInteractions(mbsc);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        Thread.interrupted();
    }

    @Test
    void shouldPropagateJmxFailureWhenAttachIsUnavailable() throws Exception {
        MBeanServerConnection mbsc = mock(MBeanServerConnection.class);
        Exception failure =
                new javax.management.InstanceNotFoundException("DiagnosticCommand missing");
        when(mbsc.invoke(any(ObjectName.class), eq("gcClassHistogram"), any(), any()))
                .thenThrow(failure);
        assertThatThrownBy(
                        () ->
                                new HeapHistogramReader()
                                        .readHistogram(
                                                new NoExecuteJCmdVirtualMachine(), mbsc, 123L, 2))
                .isSameAs(failure);
    }

    private static final String SAMPLE_HISTOGRAM =
            """
         num     #instances         #bytes  class name (module)
        -------------------------------------------------------
           1:         45231        5427720  java.lang.String (java.base@21.0.3)
           2:         23104        1848320  java.util.concurrent.ConcurrentHashMap$Node (java.base@21.0.3)
           3:          5120         819200  [B (java.base@21.0.3)
           4:          1024         122880  com.example.OrderService
        Total         74479        8218120
        """;

    @Test
    @DisplayName("readHistogram throws IllegalArgumentException when VirtualMachine is null")
    void shouldThrowWhenVmIsNull() {
        HeapHistogramReader reader = new HeapHistogramReader();
        assertThatThrownBy(
                        () ->
                                reader.readHistogram(
                                        (com.sun.tools.attach.VirtualMachine) null, 123L, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VirtualMachine cannot be null");
    }

    @Test
    @DisplayName(
            "parseHistogramStream correctly parses class rankings, instance counts, and byte sizes")
    void shouldParseHistogramStream() throws Exception {
        HeapHistogramReader reader = new HeapHistogramReader();
        ByteArrayInputStream in =
                new ByteArrayInputStream(SAMPLE_HISTOGRAM.getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = reader.parseHistogramStream(in, 12345L, 3);

        assertThat(histogram).isNotNull();
        assertThat(histogram.pid()).isEqualTo(12345L);
        assertThat(histogram.totalInstances()).isEqualTo(74479L);
        assertThat(histogram.totalBytes()).isEqualTo(8218120L);
        assertThat(histogram.totalMegabytes()).isPositive();
        assertThat(histogram.topClasses()).hasSize(3);

        assertThat(histogram.topClasses().get(0).rank()).isEqualTo(1);
        assertThat(histogram.topClasses().get(0).className()).contains("java.lang.String");
        assertThat(histogram.topClasses().get(0).instances()).isEqualTo(45231L);
        assertThat(histogram.topClasses().get(0).bytes()).isEqualTo(5427720L);
        assertThat(histogram.topClasses().get(0).megabytes()).isPositive();
        assertThat(histogram.topClasses().get(2).className())
                .isEqualTo("byte[] (java.base@21.0.3)");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "[B|byte[]",
                "[C|char[]",
                "[D|double[]",
                "[F|float[]",
                "[I|int[]",
                "[J|long[]",
                "[S|short[]",
                "[Z|boolean[]",
                "[Ljava.lang.String;|java.lang.String[]",
                "[Lcom.example.User;|com.example.User[]",
                "[[B|byte[][]",
                "[[Ljava.lang.Object;|java.lang.Object[][]",
                "[B (java.base@21.0.3)|byte[] (java.base@21.0.3)",
                "[Ljava.lang.String; (java.base@21.0.3)|java.lang.String[] (java.base@21.0.3)",
                "java.lang.String (java.base@21.0.3)|java.lang.String (java.base@21.0.3)",
                "com.example.OrderService|com.example.OrderService",
                "[|[",
                "[X|[X",
                "[Ljava.lang.String|[Ljava.lang.String"
            })
    @DisplayName(
            "normalizeClassName turns JVM array descriptors into Java type names and leaves the rest alone")
    void shouldNormalizeArrayDescriptors(String raw, String expected) {
        assertThat(HeapHistogramReader.normalizeClassName(raw)).isEqualTo(expected);
    }

    @Test
    @DisplayName("parseHistogramStream returns empty histogram for null or empty stream")
    void shouldHandleNullOrEmptyStream() throws Exception {
        HeapHistogramReader reader = new HeapHistogramReader();

        HeapHistogram nullResult = reader.parseHistogramStream(null, 123L, 10);
        assertThat(nullResult.totalInstances()).isZero();
        assertThat(nullResult.totalBytes()).isZero();
        assertThat(nullResult.topClasses()).isEmpty();

        ByteArrayInputStream emptyStream = new ByteArrayInputStream(new byte[0]);
        HeapHistogram emptyResult = reader.parseHistogramStream(emptyStream, 123L, 10);
        assertThat(emptyResult.totalInstances()).isZero();
        assertThat(emptyResult.totalBytes()).isZero();
        assertThat(emptyResult.topClasses()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"0, 2", "1, 1"})
    @DisplayName("Without a Total line, include rows outside the top N in the sums")
    void shouldCalculateTotalsWhenFooterMissing(int topN, int expectedSize) throws Exception {
        String noFooterOutput =
                """
             num     #instances         #bytes  class name
            ----------------------------------------------
               1:            10            100  java.lang.String
               2:            20            200  java.lang.Integer
            """;

        HeapHistogramReader reader = new HeapHistogramReader();
        ByteArrayInputStream in =
                new ByteArrayInputStream(noFooterOutput.getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = reader.parseHistogramStream(in, 123L, topN);

        assertThat(histogram.topClasses()).hasSize(expectedSize);
        assertThat(histogram.totalInstances()).isEqualTo(30L);
        assertThat(histogram.totalBytes()).isEqualTo(300L);
    }

    @Test
    void shouldIgnoreRowsBeforeTheHeaderAndKeepClassNamesContainingHeaderLabels() throws Exception {
        String output =
                """
                1:  1  16 com.example.BeforeHeader
                num #instances #bytes class name
                1: 10 320 com.example.instances_bytes_Cache
                2:  2  64 java.lang.String
                """;
        var in = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = new HeapHistogramReader().parseHistogramStream(in, 123L, 1);

        assertThat(histogram.topClasses()).hasSize(1);
        assertThat(histogram.topClasses().getFirst().className())
                .isEqualTo("com.example.instances_bytes_Cache");
        assertThat(histogram.totalInstances()).isEqualTo(12);
        assertThat(histogram.totalBytes()).isEqualTo(384);
    }

    @Test
    void shouldReadJvmTotalsBeyondTheClassParsingLimit() throws Exception {
        var output = new StringBuilder("num #instances #bytes class name\n---\n");
        for (int i = 1; i <= 100_001; i++) {
            output.append(i).append(": 1 16 Class").append(i).append('\n');
        }
        output.append("   Total 100001 1600016\n");
        var in = new ByteArrayInputStream(output.toString().getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = new HeapHistogramReader().parseHistogramStream(in, 123L, 1);

        assertThat(histogram.totalInstances()).isEqualTo(100_001);
        assertThat(histogram.totalBytes()).isEqualTo(1_600_016);
        assertThat(histogram.totalMegabytes()).isEqualTo(1.53);
        assertThat(histogram.topClasses()).hasSize(1);
        assertThat(histogram.topClasses().getFirst().className()).isEqualTo("Class1");
    }

    @Test
    void shouldSumTheLastParsedLineWhenTheStreamEndsAtTheLimit() throws Exception {
        String output = "---\n1: 1 16 A\n" + "\n".repeat(99_997) + "2: 2 32 B\n";
        var in = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = new HeapHistogramReader().parseHistogramStream(in, 123L, 1);

        assertThat(histogram.topClasses()).hasSize(1);
        assertThat(histogram.totalInstances()).isEqualTo(3);
        assertThat(histogram.totalBytes()).isEqualTo(48);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Total 2 invalid\n", "Total 2\n", "Total 2 9223372036854775808\n"})
    void shouldRejectPartialSumsWhenTheFooterIsUnavailable(String footer) {
        String output = "---\n1: 1 16 A\n" + "\n".repeat(99_998) + "2: 1 16 B\n" + footer;
        var in = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> new HeapHistogramReader().parseHistogramStream(in, 123L, 1))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("truncated");
    }

    @Test
    void shouldAcceptTheFooterOnTheLastScannedLine() throws Exception {
        String output = "---\n1: 1 16 A\n" + "\n".repeat(999_996) + "2: 1 16 B\nTotal 2 32\n";
        var in = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = new HeapHistogramReader().parseHistogramStream(in, 123L, 1);

        assertThat(histogram.totalInstances()).isEqualTo(2);
        assertThat(histogram.totalBytes()).isEqualTo(32);
    }

    @Test
    void shouldBoundTheFooterScan() {
        String output = "---\n1: 1 16 A\n" + "\n".repeat(999_998) + "Total 1 16\n";
        var in = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> new HeapHistogramReader().parseHistogramStream(in, 123L, 1))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("truncated");
    }

    @Test
    @DisplayName("parseHistogramStream ignores malformed rows gracefully")
    void shouldIgnoreMalformedRows() throws Exception {
        String malformedOutput =
                """
             num     #instances         #bytes  class name
            ----------------------------------------------
             invalid_row_without_parts
               NaN:         invalid        invalid  java.lang.String
               1:            50            500  java.lang.String
            Total          NaN           NaN
            """;

        HeapHistogramReader reader = new HeapHistogramReader();
        ByteArrayInputStream in =
                new ByteArrayInputStream(malformedOutput.getBytes(StandardCharsets.UTF_8));

        HeapHistogram histogram = reader.parseHistogramStream(in, 123L, 10);

        assertThat(histogram.topClasses()).hasSize(1);
        assertThat(histogram.topClasses().get(0).className()).isEqualTo("java.lang.String");
    }

    @Test
    @DisplayName(
            "parseHistogramStream aborts with InterruptedException when the thread is interrupted")
    void shouldAbortParsingWhenInterrupted() {
        byte[] data = SAMPLE_HISTOGRAM.getBytes(StandardCharsets.UTF_8);
        InputStream interrupting = new InterruptingInputStream(data);
        HeapHistogramReader reader = new HeapHistogramReader();

        try {
            assertThatThrownBy(() -> reader.parseHistogramStream(interrupting, 123L, 10))
                    .isInstanceOf(InterruptedException.class)
                    .hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static final class InterruptingInputStream extends InputStream {

        private final byte[] data;
        private int position;

        private InterruptingInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            if (position == data.length / 2) {
                Thread.currentThread().interrupt();
            }
            if (position >= data.length) {
                return -1;
            }
            return data[position++] & 0xFF;
        }
    }

    // Dummy VM class with executeJCmd for reflection test
    public static class DummyProvider extends com.sun.tools.attach.spi.AttachProvider {
        @Override
        public String name() {
            return "dummy";
        }

        @Override
        public String type() {
            return "dummy";
        }

        @Override
        public com.sun.tools.attach.VirtualMachine attachVirtualMachine(String id) {
            return null;
        }

        @Override
        public java.util.List<com.sun.tools.attach.VirtualMachineDescriptor> listVirtualMachines() {
            return java.util.List.of();
        }
    }

    public static class FakeVirtualMachine extends com.sun.tools.attach.VirtualMachine {
        protected FakeVirtualMachine() {
            super(new DummyProvider(), "123");
        }

        private String lastCommand;

        public InputStream executeJCmd(String cmd) throws Exception {
            lastCommand = cmd;
            return new ByteArrayInputStream(SAMPLE_HISTOGRAM.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void detach() {}

        @Override
        public void loadAgentLibrary(String agentLibrary, String options) {}

        @Override
        public void loadAgentPath(String agentPath, String options) {}

        @Override
        public void loadAgent(String agent, String options) {}

        @Override
        public java.util.Properties getSystemProperties() {
            return new java.util.Properties();
        }

        @Override
        public java.util.Properties getAgentProperties() {
            return new java.util.Properties();
        }

        @Override
        public void startManagementAgent(java.util.Properties agentProperties) {}

        @Override
        public String startLocalManagementAgent() {
            return null;
        }
    }

    /** {@code executeJCmd} present but throws, wrapping into {@code InvocationTargetException}. */
    public static class ThrowingVirtualMachine extends FakeVirtualMachine {
        private final Exception failure;

        protected ThrowingVirtualMachine(Exception failure) {
            this.failure = failure;
        }

        @Override
        public InputStream executeJCmd(String cmd) throws Exception {
            throw failure;
        }
    }

    @Test
    @DisplayName("readHistogram invokes executeJCmd reflectively and parses output")
    void shouldReadHistogramViaReflectiveExecuteJCmd() throws Exception {
        FakeVirtualMachine fakeVm = new FakeVirtualMachine();
        HeapHistogramReader reader = new HeapHistogramReader();

        HeapHistogram histogram = reader.readHistogram(fakeVm, 123L, 2);

        assertThat(histogram).isNotNull();
        assertThat(histogram.topClasses()).hasSize(2);
        assertThat(histogram.liveOnly()).isTrue();
        assertThat(fakeVm.lastCommand).isEqualTo("GC.class_histogram");

        HeapHistogram allObjects = reader.readHistogram(fakeVm, 123L, 2, false);
        assertThat(allObjects.liveOnly()).isFalse();
        assertThat(fakeVm.lastCommand).isEqualTo("GC.class_histogram -all");
    }

    @Test
    @DisplayName(
            "readHistogram propagates NoSuchMethodException when executeJCmd is unavailable so callers can fall back")
    void shouldPropagateMissingExecuteJCmd() {
        HeapHistogramReader reader = new HeapHistogramReader();
        com.sun.tools.attach.VirtualMachine vmWithoutJCmd = new NoExecuteJCmdVirtualMachine();

        assertThatThrownBy(() -> reader.readHistogram(vmWithoutJCmd, 123L, 2))
                .isInstanceOf(NoSuchMethodException.class);
    }

    @Test
    @DisplayName("readHistogram parses the histogram returned by the DiagnosticCommand MBean")
    void shouldReadHistogramViaDiagnosticCommandMBean() throws Exception {
        javax.management.MBeanServerConnection mbsc =
                org.mockito.Mockito.mock(javax.management.MBeanServerConnection.class);
        org.mockito.Mockito.when(
                        mbsc.invoke(
                                org.mockito.ArgumentMatchers.any(javax.management.ObjectName.class),
                                org.mockito.ArgumentMatchers.eq("gcClassHistogram"),
                                org.mockito.ArgumentMatchers.any(),
                                org.mockito.ArgumentMatchers.any()))
                .thenReturn(SAMPLE_HISTOGRAM);

        HeapHistogramReader reader = new HeapHistogramReader();
        HeapHistogram histogram = reader.readHistogram(mbsc, 123L, 2, false);

        assertThat(histogram).isNotNull();
        assertThat(histogram.pid()).isEqualTo(123L);
        assertThat(histogram.topClasses()).hasSize(2);
        assertThat(histogram.topClasses().get(0).className()).contains("java.lang.String");
        assertThat(histogram.topClasses().get(0).instances()).isEqualTo(45231L);
        assertThat(histogram.liveOnly()).isFalse();

        org.mockito.ArgumentCaptor<Object[]> arguments =
                org.mockito.ArgumentCaptor.forClass(Object[].class);
        org.mockito.Mockito.verify(mbsc)
                .invoke(
                        org.mockito.ArgumentMatchers.any(javax.management.ObjectName.class),
                        org.mockito.ArgumentMatchers.eq("gcClassHistogram"),
                        arguments.capture(),
                        org.mockito.ArgumentMatchers.any());
        assertThat((String[]) arguments.getValue()[0]).containsExactly("-all");
    }

    @Test
    @DisplayName("readHistogram uses empty MBean arguments for the default live-only mode")
    void shouldUseLiveOnlyModeByDefaultForDiagnosticCommandMBean() throws Exception {
        javax.management.MBeanServerConnection mbsc =
                org.mockito.Mockito.mock(javax.management.MBeanServerConnection.class);
        org.mockito.Mockito.when(
                        mbsc.invoke(
                                org.mockito.ArgumentMatchers.any(javax.management.ObjectName.class),
                                org.mockito.ArgumentMatchers.eq("gcClassHistogram"),
                                org.mockito.ArgumentMatchers.any(),
                                org.mockito.ArgumentMatchers.any()))
                .thenReturn(SAMPLE_HISTOGRAM);

        HeapHistogram histogram = new HeapHistogramReader().readHistogram(mbsc, 123L, 2);
        assertThat(histogram.liveOnly()).isTrue();

        org.mockito.ArgumentCaptor<Object[]> arguments =
                org.mockito.ArgumentCaptor.forClass(Object[].class);
        org.mockito.Mockito.verify(mbsc)
                .invoke(
                        org.mockito.ArgumentMatchers.any(javax.management.ObjectName.class),
                        org.mockito.ArgumentMatchers.eq("gcClassHistogram"),
                        arguments.capture(),
                        org.mockito.ArgumentMatchers.any());
        assertThat((String[]) arguments.getValue()[0]).isEmpty();
    }

    @Test
    @DisplayName("readHistogram throws IllegalArgumentException when MBeanServerConnection is null")
    void shouldThrowWhenMbscIsNull() {
        HeapHistogramReader reader = new HeapHistogramReader();
        assertThatThrownBy(
                        () ->
                                reader.readHistogram(
                                        (javax.management.MBeanServerConnection) null, 123L, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MBeanServerConnection cannot be null");
    }

    public static class NoExecuteJCmdVirtualMachine extends com.sun.tools.attach.VirtualMachine {
        protected NoExecuteJCmdVirtualMachine() {
            super(new DummyProvider(), "123");
        }

        @Override
        public void detach() {}

        @Override
        public void loadAgentLibrary(String agentLibrary, String options) {}

        @Override
        public void loadAgentPath(String agentPath, String options) {}

        @Override
        public void loadAgent(String agent, String options) {}

        @Override
        public java.util.Properties getSystemProperties() {
            return new java.util.Properties();
        }

        @Override
        public java.util.Properties getAgentProperties() {
            return new java.util.Properties();
        }

        @Override
        public void startManagementAgent(java.util.Properties agentProperties) {}

        @Override
        public String startLocalManagementAgent() {
            return null;
        }
    }
}
