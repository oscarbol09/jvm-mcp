package dev.jvmmcp.core.model;

/**
 * Diagnostic assessment of JVM memory saturation, GC pause overhead, and actionable tuning advice.
 */
public record MemoryPressure(
        MemoryPressureLevel level,
        double heapUsageRatio,
        double metaspaceUsageRatio,
        long totalGcTimeMs,
        long totalGcCount,
        String recommendation) {

    /**
     * Creates a pressure reading when only heap usage is available.
     *
     * <p>Kept for source compatibility with callers that construct this model directly.
     */
    public MemoryPressure(
            MemoryPressureLevel level,
            double heapUsageRatio,
            long totalGcTimeMs,
            long totalGcCount,
            String recommendation) {
        this(level, heapUsageRatio, 0.0, totalGcTimeMs, totalGcCount, recommendation);
    }
}
