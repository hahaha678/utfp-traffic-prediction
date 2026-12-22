package com.utfp.traffic.vo.ingest;

import com.utfp.traffic.service.TrafficIngestService;

/**
 * 高并发批量流量上报受理响应视图（HTTP 202 Accepted）。
 */
public record IngestAcceptedVO(
        int accepted,
        int flushed,
        boolean syncFlush,
        int queueSize,
        int queueCapacity
) {
    public static IngestAcceptedVO from(TrafficIngestService.IngestResult result) {
        return new IngestAcceptedVO(
                result.accepted(),
                result.flushed(),
                result.syncFlush(),
                result.queueSize(),
                result.queueCapacity()
        );
    }
}
