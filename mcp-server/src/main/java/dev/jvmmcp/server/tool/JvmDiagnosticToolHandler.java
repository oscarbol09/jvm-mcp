package dev.jvmmcp.server.tool;

import com.sun.tools.attach.VirtualMachine;
import dev.jvmmcp.core.attach.AttachResult;
import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.jmx.HeapHistogramReader;
import dev.jvmmcp.core.jmx.HikariMXBeanClient;
import dev.jvmmcp.core.jmx.JmxConnectionManager;
import dev.jvmmcp.core.jmx.MemoryMXBeanClient;
import dev.jvmmcp.core.jmx.ThreadMXBeanClient;
import dev.jvmmcp.core.model.JvmProcess;
import dev.jvmmcp.core.util.SimpleJson;
import java.lang.System.Logger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Handles JVM diagnostic tools: list_jvms, get_memory_summary, get_heap_histogram,
 * get_thread_diagnostics, get_thread_dump, get_blocked_threads, list_hikari_pools.
 */
public class JvmDiagnosticToolHandler implements ToolHandler {

    @FunctionalInterface
    public interface JmxConnector {
        JmxConnectionManager connect(VirtualMachine vm, long pid) throws Exception;
    }

    private static final Logger LOGGER = System.getLogger(JvmDiagnosticToolHandler.class.getName());
    private static final int DEFAULT_HISTOGRAM_LIMIT = 100;
    private static final int DEFAULT_TOP_CPU_LIMIT = 5;
    private static final int MAX_TOP_CPU_LIMIT = 100;

    private final JvmAttachService attachService;
    private final JmxConnector jmxConnector;
    private final Integer defaultPid;
    private final boolean restrictToDefaultPid;

    public JvmDiagnosticToolHandler() {
        this(new JvmAttachService());
    }

    public JvmDiagnosticToolHandler(JvmAttachService attachService) {
        this(attachService, defaultJmxConnector());
    }

    public JvmDiagnosticToolHandler(JvmAttachService attachService, JmxConnector jmxConnector) {
        this(attachService, jmxConnector, null, false);
    }

    JvmDiagnosticToolHandler(
            JvmAttachService attachService,
            JmxConnector jmxConnector,
            Integer defaultPid,
            boolean restrictToDefaultPid) {
        if (restrictToDefaultPid && defaultPid == null) {
            throw new IllegalArgumentException(
                    "restrictToDefaultPid requires a non-null defaultPid");
        }
        this.attachService = attachService;
        this.jmxConnector = jmxConnector;
        this.defaultPid = defaultPid;
        this.restrictToDefaultPid = restrictToDefaultPid;
    }

    public static JvmDiagnosticToolHandler withDefaultPid(
            JvmAttachService attachService, Integer defaultPid) {
        return withDefaultPid(attachService, defaultPid, false);
    }

    public static JvmDiagnosticToolHandler withDefaultPid(
            JvmAttachService attachService, Integer defaultPid, boolean restrictToDefaultPid) {
        return new JvmDiagnosticToolHandler(
                attachService, defaultJmxConnector(), defaultPid, restrictToDefaultPid);
    }

    private static JmxConnector defaultJmxConnector() {
        return (vm, pid) ->
                vm != null
                        ? JmxConnectionManager.connect(vm, pid)
                        : JmxConnectionManager.connectLocal();
    }

    private Map<String, Object> pidSchema() {
        return ToolArgs.pidSchema(defaultPid);
    }

    private List<String> requiredPidArguments() {
        return ToolArgs.requiredPidArguments(defaultPid);
    }

    private long resolvePid(Map<String, Object> args) {
        return ToolArgs.resolvePid(args, defaultPid, restrictToDefaultPid);
    }

    @Override
    public List<String> toolNames() {
        return List.of(
                "list_jvms",
                "get_memory_summary",
                "get_thread_diagnostics",
                "get_heap_histogram",
                "get_thread_dump",
                "get_blocked_threads",
                "list_hikari_pools");
    }

    @Override
    public List<Map<String, Object>> toolDefinitions() {
        return List.of(
                Map.of(
                        "name",
                        "list_jvms",
                        "title",
                        "List JVMs",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", false),
                        "description",
                        "Lists all running Java Virtual Machines on the host",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(),
                                "required",
                                List.of())),
                Map.of(
                        "name",
                        "get_memory_summary",
                        "title",
                        "Get Memory Summary",
                        "annotations",
                        Map.of(
                                "readOnlyHint",
                                false,
                                "openWorldHint",
                                false,
                                "destructiveHint",
                                false,
                                "idempotentHint",
                                false),
                        "description",
                        "Inspects JVM heap memory, pool regions, GC metrics, and allocation pressure",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of("pid", pidSchema()),
                                "required",
                                requiredPidArguments())),
                Map.of(
                        "name",
                        "get_thread_diagnostics",
                        "title",
                        "Get Thread Diagnostics",
                        "annotations",
                        Map.of(
                                "readOnlyHint",
                                false,
                                "openWorldHint",
                                false,
                                "destructiveHint",
                                false,
                                "idempotentHint",
                                false),
                        "description",
                        "Inspects JVM thread states, detects deadlocks, and reports platform threads ranked by cumulative CPU time when monitoring is available",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "pid",
                                        pidSchema(),
                                        "includeVirtualThreads",
                                        Map.of(
                                                "type",
                                                "boolean",
                                                "default",
                                                false,
                                                "description",
                                                "Include virtual-thread counts; may create a large diagnostic dump"),
                                        "topCpuLimit",
                                        Map.of(
                                                "default",
                                                DEFAULT_TOP_CPU_LIMIT,
                                                "type",
                                                "integer",
                                                "minimum",
                                                1,
                                                "maximum",
                                                MAX_TOP_CPU_LIMIT,
                                                "description",
                                                "Maximum number of top CPU threads to return (default 5)")),
                                "required",
                                requiredPidArguments())),
                Map.of(
                        "name",
                        "get_heap_histogram",
                        "title",
                        "Get Heap Histogram",
                        "annotations",
                        Map.of(
                                "readOnlyHint",
                                false,
                                "openWorldHint",
                                false,
                                "destructiveHint",
                                false,
                                "idempotentHint",
                                false),
                        "description",
                        "Retrieves a JVM heap class histogram. On HotSpot, live-only mode (default) triggers a full stop-the-world GC; set liveOnly=false to avoid that GC and include unreachable objects.",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "pid", pidSchema(),
                                        "limit",
                                                Map.of(
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        HeapHistogramReader.MAX_TOP_N,
                                                        "default",
                                                        DEFAULT_HISTOGRAM_LIMIT,
                                                        "type",
                                                        "integer",
                                                        "description",
                                                        "Limit of classes to return (default 100)"),
                                        "liveOnly",
                                                Map.of(
                                                        "type",
                                                        "boolean",
                                                        "default",
                                                        true,
                                                        "description",
                                                        "Return only live objects; on HotSpot this triggers a full stop-the-world GC. Set false to include unreachable objects without that GC.")),
                                "required",
                                requiredPidArguments())),
                Map.of(
                        "name",
                        "get_thread_dump",
                        "title",
                        "Get Thread Dump",
                        "annotations",
                        Map.of(
                                "readOnlyHint",
                                false,
                                "openWorldHint",
                                false,
                                "destructiveHint",
                                false,
                                "idempotentHint",
                                false),
                        "description",
                        "Retrieves a thread dump from the target JVM; platform-only by default, with opt-in virtual-thread details on Java 21+",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "pid",
                                        pidSchema(),
                                        "includeVirtualThreads",
                                        Map.of(
                                                "type",
                                                "boolean",
                                                "default",
                                                false,
                                                "description",
                                                "Include virtual-thread details (Java 21+); may create a large diagnostic dump")),
                                "required",
                                requiredPidArguments())),
                Map.of(
                        "name",
                        "get_blocked_threads",
                        "title",
                        "Get Blocked Threads",
                        "annotations",
                        Map.of(
                                "readOnlyHint",
                                false,
                                "openWorldHint",
                                false,
                                "destructiveHint",
                                false,
                                "idempotentHint",
                                false),
                        "description",
                        "Finds all threads currently BLOCKED on intrinsic monitor locks, optionally filtering by blocked duration threshold.",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "pid",
                                        pidSchema(),
                                        "threshold_ms",
                                        Map.of(
                                                "minimum",
                                                0,
                                                "maximum",
                                                Long.MAX_VALUE,
                                                "default",
                                                0,
                                                "type",
                                                "integer",
                                                "description",
                                                "Only return threads blocked longer than this duration in milliseconds (default: 0, returns all blocked threads)")),
                                "required",
                                requiredPidArguments())),
                Map.of(
                        "name",
                        "list_hikari_pools",
                        "title",
                        "List HikariCP Pools",
                        "annotations",
                        Map.of(
                                "readOnlyHint",
                                false,
                                "openWorldHint",
                                false,
                                "destructiveHint",
                                false,
                                "idempotentHint",
                                false),
                        "description",
                        "Lists active HikariCP connection pools, their metrics, and heuristically analyzes their health for starvation or Clock Leaps. Returns a note when no HikariCP MBeans are registered.",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of("pid", pidSchema()),
                                "required",
                                requiredPidArguments())));
    }

    @Override
    public Map<String, Object> execute(String toolName, Map<String, Object> args) throws Exception {
        List<Map<String, Object>> content = new ArrayList<>();

        if ("list_jvms".equals(toolName)) {
            List<JvmProcess> jvms = attachService.listJvms();
            if (restrictToDefaultPid && defaultPid != null) {
                long allowedPid = defaultPid.longValue();
                jvms = jvms.stream().filter(jvm -> jvm.pid() == allowedPid).toList();
            }
            content.add(Map.of("type", "text", "text", SimpleJson.toJson(jvms)));
            return Map.of("content", content);
        }

        long pid = resolvePid(args);
        boolean includeVirtualThreads =
                ("get_thread_diagnostics".equals(toolName) || "get_thread_dump".equals(toolName))
                        && ToolArgs.getBooleanArg(args, "includeVirtualThreads", false);
        boolean liveOnly =
                "get_heap_histogram".equals(toolName)
                        && ToolArgs.getBooleanArg(args, "liveOnly", true);
        int histogramLimit = DEFAULT_HISTOGRAM_LIMIT;
        if ("get_heap_histogram".equals(toolName)) {
            histogramLimit =
                    ToolArgs.getIntArg(
                            args,
                            "limit",
                            DEFAULT_HISTOGRAM_LIMIT,
                            1,
                            HeapHistogramReader.MAX_TOP_N);
        }
        int topCpuLimit = DEFAULT_TOP_CPU_LIMIT;
        if ("get_thread_diagnostics".equals(toolName)) {
            topCpuLimit =
                    ToolArgs.getIntArg(
                            args, "topCpuLimit", DEFAULT_TOP_CPU_LIMIT, 1, MAX_TOP_CPU_LIMIT);
        }
        long thresholdMs = 0;
        if ("get_blocked_threads".equals(toolName)) {
            thresholdMs = ToolArgs.getLongArg(args, "threshold_ms", false);
            if (thresholdMs < 0) {
                throw new IllegalArgumentException(
                        "threshold_ms must be >= 0, got: " + thresholdMs);
            }
        }
        AttachResult attachResult = attachService.attach(String.valueOf(pid));
        if (!attachResult.isSuccessful()) {
            throw new IllegalStateException(attachResult.message());
        }

        VirtualMachine vm = attachResult.virtualMachine().orElse(null);
        boolean detached = false;
        try {
            try (JmxConnectionManager jmxManager = jmxConnector.connect(vm, pid)) {
                detached = true;

                if ("get_memory_summary".equals(toolName)) {
                    try (MemoryMXBeanClient memoryClient =
                            new MemoryMXBeanClient(jmxManager.getMBeanServerConnection())) {
                        content.add(
                                Map.of(
                                        "type",
                                        "text",
                                        "text",
                                        SimpleJson.toJson(memoryClient.getHeapSummary(pid))));
                    }
                } else if ("get_heap_histogram".equals(toolName)) {
                    HeapHistogramReader histoReader = new HeapHistogramReader();
                    content.add(
                            Map.of(
                                    "type",
                                    "text",
                                    "text",
                                    SimpleJson.toJson(
                                            histoReader.readHistogram(
                                                    vm,
                                                    jmxManager.getMBeanServerConnection(),
                                                    pid,
                                                    histogramLimit,
                                                    liveOnly))));
                } else if ("get_thread_diagnostics".equals(toolName)) {
                    String javaSpecificationVersion =
                            includeVirtualThreads ? getJavaSpecificationVersion(vm) : null;
                    try (ThreadMXBeanClient threadClient =
                            new ThreadMXBeanClient(jmxManager.getMBeanServerConnection())) {
                        Map<String, Object> diagnostics = new LinkedHashMap<>();
                        diagnostics.put(
                                "summary",
                                includeVirtualThreads
                                        ? threadClient.getThreadSummary(
                                                pid, true, javaSpecificationVersion)
                                        : threadClient.getThreadSummary(pid));
                        diagnostics.put("deadlocks", threadClient.detectDeadlocks());
                        diagnostics.put(
                                "topCpuThreads", threadClient.getTopCpuThreads(pid, topCpuLimit));
                        content.add(Map.of("type", "text", "text", SimpleJson.toJson(diagnostics)));
                    }
                } else if ("get_thread_dump".equals(toolName)) {
                    String javaSpecificationVersion =
                            includeVirtualThreads ? getJavaSpecificationVersion(vm) : null;
                    try (ThreadMXBeanClient threadClient =
                            new ThreadMXBeanClient(jmxManager.getMBeanServerConnection())) {
                        content.add(
                                Map.of(
                                        "type",
                                        "text",
                                        "text",
                                        SimpleJson.toJson(
                                                includeVirtualThreads
                                                        ? threadClient.getThreadDump(
                                                                pid,
                                                                false,
                                                                false,
                                                                true,
                                                                javaSpecificationVersion)
                                                        : threadClient.getThreadDump(
                                                                pid, false, false))));
                    }
                } else if ("get_blocked_threads".equals(toolName)) {
                    try (ThreadMXBeanClient threadClient =
                            new ThreadMXBeanClient(jmxManager.getMBeanServerConnection())) {
                        content.add(
                                Map.of(
                                        "type",
                                        "text",
                                        "text",
                                        SimpleJson.toJson(
                                                threadClient.findBlockedThreads(thresholdMs))));
                    }
                } else if ("list_hikari_pools".equals(toolName)) {
                    try (HikariMXBeanClient hikariClient =
                            new HikariMXBeanClient(jmxManager.getMBeanServerConnection())) {
                        content.add(
                                Map.of(
                                        "type",
                                        "text",
                                        "text",
                                        SimpleJson.toJson(hikariClient.getPools())));
                    }
                } else {
                    throw new IllegalArgumentException("Unknown JVM diagnostic tool: " + toolName);
                }
            }
        } finally {
            if (vm != null && !detached) {
                try {
                    attachService.detach(vm);
                } catch (Exception e) {
                    LOGGER.log(
                            Logger.Level.DEBUG,
                            "Failed to detach from JVM " + pid + " during cleanup",
                            e);
                }
            }
        }

        return Map.of("content", content);
    }

    private String getJavaSpecificationVersion(VirtualMachine vm) {
        try {
            return vm == null
                    ? System.getProperty("java.specification.version")
                    : vm.getSystemProperties().getProperty("java.specification.version");
        } catch (Exception e) {
            LOGGER.log(
                    Logger.Level.DEBUG,
                    "Failed to read java.specification.version from target JVM",
                    e);
            return null;
        }
    }
}
