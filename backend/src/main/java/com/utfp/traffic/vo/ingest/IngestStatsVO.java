package com.utfp.traffic.vo.ingest;

import com.utfp.traffic.service.TrafficIngestService;

import java.util.Map;

/**
 * 高并发异步上报管道实时状态视图（/api/v1/ingest/stats）。
 */
public record IngestStatsVO(
        int queueSize,
        int queuedCount,
        int inFlightCount,
        int queueCapacity,
        int availablePermits,
        long acceptedCount,
        long flushedCount,
        long persistedCount,
        long deduplicatedCount,
        long failedCount,
        long rejectedCount,
        long batchFlushes,
        int flushBatchSize,
        long flushIntervalMs,
        int stationCacheSize
) {
    public static IngestStatsVO from(Map<String, Object> stats) {
        if (stats == null || stats.isEmpty()) {
            return new IngestStatsVO(
                    0, 0, 0,
                    TrafficIngestService.DEFAULT_QUEUE_CAPACITY,
                    TrafficIngestService.DEFAULT_QUEUE_CAPACITY,
                    0L, 0L, 0L, 0L, 0L, 0L, 0L,
                    TrafficIngestService.DEFAULT_FLUSH_BATCH_SIZE,
                    TrafficIngestService.DEFAULT_FLUSH_INTERVAL_MS,
                    0
            );
        }
        long flushed = toLong(stats.get("flushedCount"));
        return new IngestStatsVO(
                toInt(stats.get("queueSize"), 0),
                toInt(stats.get("queuedCount"), 0),
                toInt(stats.get("inFlightCount"), 0),
                toInt(stats.get("queueCapacity"), TrafficIngestService.DEFAULT_QUEUE_CAPACITY),
                toInt(stats.get("availablePermits"), 0),
                toLong(stats.get("acceptedCount")),
                flushed,
                stats.containsKey("persistedCount") ? toLong(stats.get("persistedCount")) : flushed,
                toLong(stats.get("deduplicatedCount")),
                toLong(stats.get("failedCount")),
                toLong(stats.get("rejectedCount")),
                toLong(stats.get("batchFlushes")),
                toInt(stats.get("flushBatchSize"), TrafficIngestService.DEFAULT_FLUSH_BATCH_SIZE),
                toLong(stats.get("flushIntervalMs"), TrafficIngestService.DEFAULT_FLUSH_INTERVAL_MS),
                toInt(stats.get("stationCacheSize"), 0)
        );
    }

    private static int toInt(Object val, int defaultValue) {
        return val instanceof Number num ? num.intValue() : defaultValue;
    }

    private static long toLong(Object val) {
        return toLong(val, 0L);
    }

    private static long toLong(Object val, long defaultValue) {
        return val instanceof Number num ? num.longValue() : defaultValue;
    }
}
