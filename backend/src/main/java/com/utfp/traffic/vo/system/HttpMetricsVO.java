package com.utfp.traffic.vo.system;

/**
 * HTTP 接口延迟与慢请求统计视图。
 */
public record HttpMetricsVO(
        long totalRequests,
        double avgLatencyMs,
        double maxLatencyMs,
        long slowRequestThresholdMs,
        long slowRequestTotal
) {
}
