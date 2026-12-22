package com.utfp.traffic.vo.system;

/**
 * JVM 运行态指标视图。
 */
public record JvmMetricsVO(
        double heapUsedMb,
        double heapMaxMb,
        double heapUsagePercent,
        double nonHeapUsedMb,
        long uptimeSeconds,
        int availableProcessors,
        double systemCpuLoadPercent,
        double processCpuLoadPercent,
        long gcCount,
        long gcTimeMs
) {
}
