package dev.jvmmcp.core.jmx;

import dev.jvmmcp.core.model.*;
import dev.jvmmcp.core.port.MemoryDiagnosticPort;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.management.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.management.MBeanServerConnection;

/** Diagnostic client querying JVM Memory and Garbage Collector MXBeans via JMX. */
public class MemoryMXBeanClient implements MemoryDiagnosticPort {

    private static final Logger LOGGER = System.getLogger(MemoryMXBeanClient.class.getName());

    private final MBeanServerConnection mbsc;

    public MemoryMXBeanClient(MBeanServerConnection mbsc) {
        if (mbsc == null) {
            throw new IllegalArgumentException("MBeanServerConnection cannot be null.");
        }
        this.mbsc = mbsc;
    }

    public HeapSummary getHeapSummary(long pid) throws IOException {
        MemoryMXBean memoryMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.MEMORY_MXBEAN_NAME, MemoryMXBean.class);

        RuntimeMXBean runtimeMXBean =
                ManagementFactory.newPlatformMXBeanProxy(
                        mbsc, ManagementFactory.RUNTIME_MXBEAN_NAME, RuntimeMXBean.class);

        long uptimeMs = runtimeMXBean.getUptime();

        MemoryUsageInfo heapUsage = MemoryUsageInfo.from(memoryMXBean.getHeapMemoryUsage());
        MemoryUsageInfo nonHeapUsage = MemoryUsageInfo.from(memoryMXBean.getNonHeapMemoryUsage());

        List<MemoryPoolInfo> pools = getMemoryPools();
        List<GarbageCollectorInfo> gcs = getGarbageCollectors();
        List<BufferPoolInfo> bufferPools = getBufferPools();

        MemoryPressure pressure = evaluatePressure(heapUsage, pools, gcs, uptimeMs);
        ClassLoadingInfo classLoading = getClassLoadingInfo();

        return new HeapSummary(
                pid, heapUsage, nonHeapUsage, pools, gcs, pressure, classLoading, bufferPools);
    }

    public ClassLoadingInfo getClassLoadingInfo() {
        try {
            ClassLoadingMXBean classLoadingMXBean =
                    ManagementFactory.newPlatformMXBeanProxy(
                            mbsc,
                            ManagementFactory.CLASS_LOADING_MXBEAN_NAME,
                            ClassLoadingMXBean.class);
            return new ClassLoadingInfo(
                    classLoadingMXBean.getLoadedClassCount(),
                    classLoadingMXBean.getTotalLoadedClassCount(),
                    classLoadingMXBean.getUnloadedClassCount());
        } catch (Exception e) {
            LOGGER.log(Logger.Level.DEBUG, "Could not query ClassLoadingMXBean", e);
            return null;
        }
    }

    public List<MemoryPoolInfo> getMemoryPools() throws IOException {
        List<MemoryPoolInfo> poolInfos = new ArrayList<>();
        List<MemoryPoolMXBean> poolBeans =
                ManagementFactory.getPlatformMXBeans(mbsc, MemoryPoolMXBean.class);

        for (MemoryPoolMXBean bean : poolBeans) {
            MemoryUsageInfo usage = MemoryUsageInfo.from(bean.getUsage());
            MemoryUsageInfo peak = MemoryUsageInfo.from(bean.getPeakUsage());
            poolInfos.add(new MemoryPoolInfo(bean.getName(), bean.getType().name(), usage, peak));
        }

        return poolInfos;
    }

    public List<BufferPoolInfo> getBufferPools() throws IOException {
        List<BufferPoolInfo> bufferPoolInfos = new ArrayList<>();
        List<BufferPoolMXBean> bufferPoolBeans =
                ManagementFactory.getPlatformMXBeans(mbsc, BufferPoolMXBean.class);

        for (BufferPoolMXBean bean : bufferPoolBeans) {
            bufferPoolInfos.add(
                    new BufferPoolInfo(
                            bean.getName(),
                            bean.getCount(),
                            bean.getTotalCapacity(),
                            bean.getMemoryUsed()));
        }

        return bufferPoolInfos;
    }

    public List<GarbageCollectorInfo> getGarbageCollectors() throws IOException {
        List<GarbageCollectorInfo> gcInfos = new ArrayList<>();
        List<GarbageCollectorMXBean> gcBeans =
                ManagementFactory.getPlatformMXBeans(mbsc, GarbageCollectorMXBean.class);

        for (GarbageCollectorMXBean bean : gcBeans) {
            gcInfos.add(
                    new GarbageCollectorInfo(
                            bean.getName(),
                            bean.getCollectionCount(),
                            bean.getCollectionTime(),
                            bean.getMemoryPoolNames()));
        }

        return gcInfos;
    }

    public MemoryPressure evaluatePressure(
            MemoryUsageInfo heapUsage,
            List<MemoryPoolInfo> pools,
            List<GarbageCollectorInfo> gcs,
            long uptimeMs) {
        double heapRatio =
                heapUsage.maxBytes() > 0
                        ? (double) heapUsage.usedBytes() / (double) heapUsage.maxBytes()
                        : (heapUsage.committedBytes() > 0
                                ? (double) heapUsage.usedBytes()
                                        / (double) heapUsage.committedBytes()
                                : 0.0);

        double maxMetaspaceRatio = 0.0;
        for (MemoryPoolInfo pool : pools) {
            if (pool == null || pool.name() == null || pool.usage() == null) {
                continue;
            }
            String name = pool.name().toLowerCase(Locale.ROOT);
            if (name.contains("metaspace") || name.contains("compressed class space")) {
                MemoryUsageInfo usage = pool.usage();
                if (usage.maxBytes() > 0) {
                    double ratio = (double) usage.usedBytes() / usage.maxBytes();
                    if (ratio > maxMetaspaceRatio) {
                        maxMetaspaceRatio = ratio;
                    }
                }
            }
        }

        double maxMemoryRatio = Math.max(heapRatio, maxMetaspaceRatio);

        // -1 means the MXBean has no reading. Cycle collectors overlap the mutator,
        // so the alarm ratio uses pause time only. totalGcTimeMs still sums every
        // reading.
        long totalGcTime = 0;
        long totalGcCount = 0;
        long pauseGcTime = 0;
        for (GarbageCollectorInfo gc : gcs) {
            long time = Math.max(0, gc.collectionTimeMs());
            long count = Math.max(0, gc.collectionCount());
            totalGcTime += time;
            totalGcCount += count;
            if (isPauseCollector(gc.name())) {
                pauseGcTime += time;
            }
        }

        double gcOverhead =
                uptimeMs > 0 ? Math.min(1.0, (double) pauseGcTime / (double) uptimeMs) : 0.0;

        MemoryPressureLevel level;
        String recommendation;

        if (gcOverhead >= 0.20) {
            level = MemoryPressureLevel.CRITICAL;
            recommendation =
                    "CRITICAL: GC Lifetime Overhead is "
                            + Math.round(gcOverhead * 100)
                            + "% (accumulated GC pause time over JVM uptime). The JVM is spending excessive time in Garbage Collection (Thrashing), severely degrading throughput. Inspect for memory leaks.";
        } else if (maxMemoryRatio >= 0.95) {
            level = MemoryPressureLevel.CRITICAL;
            if (maxMetaspaceRatio >= 0.95) {
                recommendation =
                        "CRITICAL: Metaspace/Class Space utilization exceeds 95%. Immediate risk of java.lang.OutOfMemoryError: Metaspace. Recommend checking for ClassLoader leaks or increasing -XX:MaxMetaspaceSize.";
            } else {
                recommendation =
                        "CRITICAL: Heap utilization exceeds 95%. Immediate risk of java.lang.OutOfMemoryError: Java heap space. Recommend inspecting heap histogram for memory leaks or increasing -Xmx.";
            }
        } else if (maxMemoryRatio >= 0.85 || gcOverhead >= 0.10) {
            level = MemoryPressureLevel.ELEVATED;
            if (gcOverhead >= 0.10) {
                recommendation =
                        "ELEVATED: GC Overhead is "
                                + Math.round(gcOverhead * 100)
                                + "% (accumulated GC pause time over JVM uptime). Frequent GC cycles are introducing latency spikes. Monitor object allocation rates.";
            } else {
                recommendation = "ELEVATED: Memory utilization exceeds 85%. Monitor memory pools.";
            }
        } else {
            level = MemoryPressureLevel.NORMAL;
            recommendation =
                    "NORMAL: Memory consumption is healthy (< 85% utilization). Garbage collection pauses are within normal thresholds.";
        }

        // the level follows the fuller of heap and metaspace, but the ratio reported is
        // the heap's
        // own
        return new MemoryPressure(
                level,
                Math.round(heapRatio * 100.0) / 100.0,
                Math.round(maxMetaspaceRatio * 100.0) / 100.0,
                totalGcTime,
                totalGcCount,
                recommendation);
    }

    /** Pause collectors stop the mutator. Concurrent and cycle beans do not. */
    private static boolean isPauseCollector(String name) {
        if (name == null) {
            return true;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return !lower.contains("concurrent") && !lower.endsWith("cycles");
    }

    @Override
    public void close() throws Exception {
        // Client itself holds no native resources; JmxConnectionManager manages the
        // transport.
    }
}
