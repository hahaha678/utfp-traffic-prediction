package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.service.TrafficIngestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Tag(name = "11. 高并发流量上报网关", description = "高并发交通流量批量异步上报、队列背压削峰与管道实时状态观测")
@RestController
@RequestMapping("/api/v1/ingest")
public class IngestController {
    private final TrafficIngestService trafficIngestService;

    public IngestController(TrafficIngestService trafficIngestService) {
        this.trafficIngestService = trafficIngestService;
    }

    @Operation(
            summary = "高并发批量上报交通流数据",
            description = "单次支持 1~500 条记录，默认异步入队削峰返回 HTTP 202 Accepted（code=202）；支持 syncFlush=true 同步串行刷盘"
    )
    @PostMapping("/traffic")
    @PreAuthorize("hasRole('ADMIN')")
    @RateLimit(
            dimension = RateLimit.Dimension.USER,
            maxRequests = 120,
            windowSeconds = 10,
            key = "ingest:traffic",
            message = "流量上报请求过于频繁，请稍后重试"
    )
    public ResponseEntity<ApiResponse<Map<String, Object>>> ingestTraffic(@RequestBody IngestBatchRequest request) {
        if (request == null || request.getRecords() == null || request.getRecords().isEmpty()) {
            throw new IllegalArgumentException("上报记录列表 records 不能为空（单次需 1~500 条）");
        }
        if (request.getRecords().size() > TrafficIngestService.MAX_REQUEST_BATCH_SIZE) {
            throw new IllegalArgumentException("单次批量上报最多支持 " + TrafficIngestService.MAX_REQUEST_BATCH_SIZE + " 条记录");
        }

        TrafficIngestService.IngestResult result = trafficIngestService.ingestBatch(
                request.getRecords(), request.isSyncFlush());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("accepted", result.accepted());
        data.put("flushed", result.flushed());
        data.put("syncFlush", result.syncFlush());
        data.put("queueSize", result.queueSize());
        data.put("queueCapacity", result.queueCapacity());

        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new ApiResponse<>(202, "accepted", data));
    }

    @Operation(summary = "查询异步上报管道实时状态", description = "返回当前队列水位、累计接收/落盘/去重/失败/背压拒绝数等实时指标")
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(trafficIngestService.getStats());
    }

    public static class IngestBatchRequest {
        private List<TrafficIngestService.IngestRecordItem> records;
        private boolean syncFlush;

        public List<TrafficIngestService.IngestRecordItem> getRecords() { return records; }
        public void setRecords(List<TrafficIngestService.IngestRecordItem> records) { this.records = records; }
        public boolean isSyncFlush() { return syncFlush; }
        public void setSyncFlush(boolean syncFlush) { this.syncFlush = syncFlush; }
    }
}
