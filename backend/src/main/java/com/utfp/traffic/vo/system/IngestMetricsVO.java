package com.utfp.traffic.vo.system;

import com.utfp.traffic.service.TrafficIngestService;

import java.util.Map;

/**
 * 异步上报削峰队列统计视图。
 */
public record IngestMetricsVO(
        int queueSize,
        int queueCapacity,
        int availablePermits,
        long acceptedCount,
        long flushedCount,
        long deduplicatedCount,
        long failedCount,
        long rejectedCount,
        long batchFlushes
) {
    public static IngestMetricsVO empty() {
        return new IngestMetricsVO(
                0,
                TrafficIngestService.DEFAULT_QUEUE_CAPACITY,
                TrafficIngestService.DEFAULT_QUEUE_CAPACITY,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L
        );
    }

    public static IngestMetricsVO from(Map<String, Object> stats) {
        if (stats == null || stats.isEmpty()) {
            return empty();
        }
        return new IngestMetricsVO(
                toInt(stats.get("queueSize"), 0),
                toInt(stats.get("queueCapacity"), TrafficIngestService.DEFAULT_QUEUE_CAPACITY),
                toInt(stats.get("availablePermits"), 0),
                toLong(stats.get("acceptedCount")),
                toLong(stats.get("flushedCount")),
                toLong(stats.get("deduplicatedCount")),
                toLong(stats.get("failedCount")),
                toLong(stats.get("rejectedCount")),
                toLong(stats.get("batchFlushes"))
        );
    }

    private static int toInt(Object val, int defaultValue) {
        return val instanceof Number num ? num.intValue() : defaultValue;
    }

    private static long toLong(Object val) {
        return val instanceof Number num ? num.longValue() : 0L;
    }
}
