package com.utfp.traffic.vo.system;

import com.utfp.traffic.infra.SlowRequestTracker;

import java.util.Collections;
import java.util.List;

/**
 * 系统运行态可观测性聚合快照视图。
 */
public record ObservabilityVO(
        String traceId,
        String timestamp,
        JvmMetricsVO jvm,
        HttpMetricsVO http,
        MiddlewareStatusVO middleware,
        IngestMetricsVO ingest,
        List<SlowRequestTracker.SlowRequestRecord> slowRequests
) {
    public ObservabilityVO {
        slowRequests = slowRequests == null
                ? Collections.emptyList()
                : List.copyOf(slowRequests);
    }
}
