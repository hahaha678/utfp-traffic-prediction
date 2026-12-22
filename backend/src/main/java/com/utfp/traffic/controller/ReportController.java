package com.utfp.traffic.controller;

import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.service.ReportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.charset.StandardCharsets;

@Tag(name = "8. 统计报表导出", description = "历史流量监测与拥堵预警工单统计 CSV 报表导出")
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {
    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final ReportService reportService;

    public ReportController(ReportService reportService) {
        this.reportService = reportService;
    }

    @Operation(summary = "导出历史流量统计报表 (CSV)",
            description = "按卡口或行政区筛选历史交通流量监测数据，导出 UTF-8（带 BOM）编码的 CSV 文件")
    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 15, windowSeconds = 60, key = "reports:traffic-export")
    @AuditLog(
            action = "EXPORT_TRAFFIC_REPORT",
            target = "'导出历史流量报表（stationId=' + (#stationId != null ? #stationId : '全部') + ', district=' + (#district != null && !#district.isBlank() ? #district.trim() : '全部') + ', limit=' + (#limit != null ? #limit : 500) + '）'"
    )
    @GetMapping("/traffic-export")
    public ResponseEntity<StreamingResponseBody> exportTrafficReport(
            @RequestParam(required = false) Long stationId,
            @RequestParam(required = false) String district,
            @RequestParam(defaultValue = "500") Integer limit,
            Authentication auth,
            HttpServletRequest httpReq) {
        StreamingResponseBody body = reportService.exportTrafficReportStream(stationId, district, limit);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"traffic_report.csv\"")
                .contentType(TEXT_CSV_UTF8)
                .body(body);
    }

    @Operation(summary = "导出拥堵预警统计报表 (CSV)",
            description = "按工单状态或卡口筛选拥堵预警工单，关联卡口与处置人信息并导出 UTF-8（带 BOM）编码的 CSV 文件")
    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 15, windowSeconds = 60, key = "reports:alerts-export")
    @AuditLog(
            action = "EXPORT_ALERT_REPORT",
            target = "'导出预警统计报表（status=' + (#status != null ? #status : '全部') + ', stationId=' + (#stationId != null ? #stationId : '全部') + '）'"
    )
    @GetMapping("/alerts-export")
    public ResponseEntity<StreamingResponseBody> exportAlertsReport(
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) Long stationId,
            Authentication auth,
            HttpServletRequest httpReq) {
        StreamingResponseBody body = reportService.exportAlertsReportStream(status, stationId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"alerts_report.csv\"")
                .contentType(TEXT_CSV_UTF8)
                .body(body);
    }

    static String escapeCsvCell(Object value) {
        return ReportService.escapeCsvCell(value);
    }
}
