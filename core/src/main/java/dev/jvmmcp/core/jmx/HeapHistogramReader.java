package dev.jvmmcp.core.jmx;

import com.sun.tools.attach.VirtualMachine;
import dev.jvmmcp.core.model.ClassHistogramItem;
import dev.jvmmcp.core.model.HeapHistogram;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.System.Logger;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;

/**
 * Executes and parses JVM class histograms ({@code GC.class_histogram}) over the Attach API, with a
 * JMX DiagnosticCommand fallback for runtimes where {@code executeJCmd} is unavailable. Live-only
 * histograms trigger a full stop-the-world GC on HotSpot; all-object histograms do not.
 */
public class HeapHistogramReader {

    private static final String DIAGNOSTIC_COMMAND_MBEAN =
            "com.sun.management:type=DiagnosticCommand";
    public static final int DEFAULT_TOP_N = 50;
    public static final int MAX_TOP_N = 1000;
    private static final int MAX_PARSED_LINES = 100_000;
    private static final Logger LOGGER = System.getLogger(HeapHistogramReader.class.getName());

    /** Reads a live-only histogram using Attach first, with a JMX fallback. */
    public HeapHistogram readHistogram(
            VirtualMachine vm, MBeanServerConnection mbsc, long pid, int topN) throws Exception {
        return readHistogram(vm, mbsc, pid, topN, true);
    }

    /**
     * Reads through Attach when available, falling back to JMX if executeJCmd is missing,
     * inaccessible, or rejected by the target JVM ({@code InvocationTargetException}). A null VM
     * uses JMX directly for self-inspection. Parsing failures and interrupts propagate without
     * retrying. The caller retains ownership of both connections.
     */
    public HeapHistogram readHistogram(
            VirtualMachine vm, MBeanServerConnection mbsc, long pid, int topN, boolean liveOnly)
            throws Exception {
        if (vm != null) {
            try {
                return readHistogram(vm, pid, topN, liveOnly);
            } catch (NoSuchMethodException
                    | IllegalAccessException
                    | java.lang.reflect.InaccessibleObjectException e) {
                // HotSpot-specific executeJCmd may be unavailable or blocked by module access.
            } catch (java.lang.reflect.InvocationTargetException e) {
                // Reflective invoke wraps target failures; unwrap interrupts, otherwise fall back.
                Throwable cause = e.getCause();
                if (cause instanceof InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
                // executeJCmd present but rejected by the target JVM — try JMX DiagnosticCommand.
            }
        }
        return readHistogram(mbsc, pid, topN, liveOnly);
    }

    public HeapHistogram readHistogram(VirtualMachine vm, long pid, int topN) throws Exception {
        return readHistogram(vm, pid, topN, true);
    }

    /**
     * Reads a class histogram. Live-only mode triggers a full stop-the-world GC on HotSpot;
     * requesting all objects avoids that GC and includes unreachable objects.
     */
    public HeapHistogram readHistogram(VirtualMachine vm, long pid, int topN, boolean liveOnly)
            throws Exception {
        if (vm == null) {
            throw new IllegalArgumentException(
                    "VirtualMachine cannot be null to read live heap histogram.");
        }

        Method executeJCmdMethod = vm.getClass().getMethod("executeJCmd", String.class);
        String command = liveOnly ? "GC.class_histogram" : "GC.class_histogram -all";
        try (InputStream in = (InputStream) executeJCmdMethod.invoke(vm, command)) {
            return parseHistogramStream(in, pid, topN, liveOnly);
        }
    }

    /**
     * Reads the heap histogram through the platform {@code
     * com.sun.management:type=DiagnosticCommand} MBean, as a fallback for modular runtimes without
     * {@code --add-opens jdk.attach/sun.tools.attach}, non-HotSpot JVMs, and self-inspection
     * without a {@link VirtualMachine} handle.
     */
    public HeapHistogram readHistogram(MBeanServerConnection mbsc, long pid, int topN)
            throws Exception {
        return readHistogram(mbsc, pid, topN, true);
    }

    public HeapHistogram readHistogram(
            MBeanServerConnection mbsc, long pid, int topN, boolean liveOnly) throws Exception {
        if (mbsc == null) {
            throw new IllegalArgumentException(
                    "MBeanServerConnection cannot be null to read live heap histogram.");
        }

        Object result =
                mbsc.invoke(
                        new ObjectName(DIAGNOSTIC_COMMAND_MBEAN),
                        "gcClassHistogram",
                        new Object[] {liveOnly ? new String[0] : new String[] {"-all"}},
                        new String[] {String[].class.getName()});

        if (result == null) {
            return new HeapHistogram(pid, 0, 0, 0.0, List.of(), liveOnly);
        }

        return parseHistogramStream(
                new ByteArrayInputStream(result.toString().getBytes(StandardCharsets.UTF_8)),
                pid,
                topN,
                liveOnly);
    }

    public HeapHistogram parseHistogramStream(InputStream in, long pid, int topN) throws Exception {
        return parseHistogramStream(in, pid, topN, true);
    }

    public HeapHistogram parseHistogramStream(InputStream in, long pid, int topN, boolean liveOnly)
            throws Exception {
        if (in == null) {
            return new HeapHistogram(pid, 0, 0, 0.0, List.of(), liveOnly);
        }

        int effectiveTopN = topN <= 0 ? DEFAULT_TOP_N : Math.min(topN, MAX_TOP_N);
        List<ClassHistogramItem> items = new ArrayList<>();
        long totalInstances = 0;
        long totalBytes = 0;
        long parsedTotalInstances = 0;
        long parsedTotalBytes = 0;

        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            boolean headerFound = false;
            int parsedLines = 0;

            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Heap histogram parsing interrupted");
                }
                line = reader.readLine();
                if (line == null) {
                    break;
                }
                if (++parsedLines > MAX_PARSED_LINES) {
                    break;
                }
                line = line.trim();
                if (line.startsWith("---")
                        || (line.contains("instances") && line.contains("bytes"))) {
                    headerFound = true;
                    continue;
                }
                if (!headerFound || line.isBlank()) {
                    continue;
                }

                if (line.startsWith("Total")) {
                    String[] totalParts = line.split("\\s+");
                    if (totalParts.length >= 3) {
                        try {
                            totalInstances = Long.parseLong(totalParts[1]);
                            totalBytes = Long.parseLong(totalParts[2]);
                        } catch (NumberFormatException e) {
                            LOGGER.log(
                                    Logger.Level.DEBUG,
                                    "Could not parse the totals line of the class histogram: "
                                            + line,
                                    e);
                        }
                    }
                    continue;
                }

                String[] parts = line.split("\\s+", 4);
                if (parts.length >= 4) {
                    try {
                        String rankStr = parts[0].replace(":", "");
                        int rank = Integer.parseInt(rankStr);
                        long instances = Long.parseLong(parts[1]);
                        long bytes = Long.parseLong(parts[2]);
                        String className = normalizeClassName(parts[3]);

                        parsedTotalInstances += instances;
                        parsedTotalBytes += bytes;

                        if (items.size() < effectiveTopN) {
                            items.add(ClassHistogramItem.of(rank, instances, bytes, className));
                        }
                    } catch (NumberFormatException e) {
                        LOGGER.log(
                                Logger.Level.DEBUG,
                                "Could not parse the class histogram line: " + line,
                                e);
                    }
                }
            }
        }

        if (totalBytes == 0) {
            totalBytes = parsedTotalBytes;
            totalInstances = parsedTotalInstances;
        }

        double totalMb = totalBytes / (1024.0 * 1024.0);
        return new HeapHistogram(
                pid,
                totalInstances,
                totalBytes,
                Math.round(totalMb * 100.0) / 100.0,
                items,
                liveOnly);
    }

    /**
     * Rewrites a JVM array descriptor, as {@code GC.class_histogram} prints it, as a Java type
     * name: {@code [B} becomes {@code byte[]}, {@code [[Ljava.lang.Object;} becomes {@code
     * java.lang.Object[][]}. A trailing module, such as {@code (java.base@21.0.3)}, is kept.
     * Anything else is returned as given.
     */
    static String normalizeClassName(String raw) {
        if (raw == null || !raw.startsWith("[")) {
            return raw;
        }
        int space = raw.indexOf(' ');
        String descriptor = space < 0 ? raw : raw.substring(0, space);
        String rest = space < 0 ? "" : raw.substring(space);
        int dimensions = 0;
        while (dimensions < descriptor.length() && descriptor.charAt(dimensions) == '[') {
            dimensions++;
        }
        String element = descriptor.substring(dimensions);
        String type =
                switch (element) {
                    case "B" -> "byte";
                    case "C" -> "char";
                    case "D" -> "double";
                    case "F" -> "float";
                    case "I" -> "int";
                    case "J" -> "long";
                    case "S" -> "short";
                    case "Z" -> "boolean";
                    default ->
                            element.length() > 2 && element.startsWith("L") && element.endsWith(";")
                                    ? element.substring(1, element.length() - 1)
                                    : null;
                };
        return type == null ? raw : type + "[]".repeat(dimensions) + rest;
    }
}
