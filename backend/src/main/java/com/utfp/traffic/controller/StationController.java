package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.dto.station.StationCreateRequest;
import com.utfp.traffic.dto.station.StationUpdateRequest;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.Idempotent;
import com.utfp.traffic.service.StationService;
import com.utfp.traffic.vo.station.CsvImportResultVO;
import com.utfp.traffic.vo.station.StationHistoryRecordVO;
import com.utfp.traffic.vo.station.StationVO;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Tag(name = "3. 监测卡口与 CSV 数据管理", description = "卡口 CRUD、24h 历史流量曲线、CSV 模板下载与批量导入")
@RestController
@RequestMapping("/api/v1")
public class StationController {
    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final StationService stationService;

    public StationController(StationService stationService) {
        this.stationService = stationService;
    }

    @GetMapping("/stations")
    public ApiResponse<?> list(@RequestParam(required = false) String keyword,
                               @RequestParam(required = false) Integer page,
                               @RequestParam(required = false) Integer size) {
        if (page == null && size == null) {
            return ApiResponse.ok(stationService.listAllStations(keyword));
        }
        return ApiResponse.ok(stationService.listStationsPage(keyword, page, size));
    }

    @PostMapping("/stations")
    @PreAuthorize("hasRole('ADMIN')")
    @Idempotent(ttlSeconds = 10, message = "请勿重复创建卡口")
    @AuditLog(
            action = "CREATE_STATION",
            target = "'新增卡口 #' + #result.data?.id() + ' ' + #result.data?.stationName() + '（' + #result.data?.stationCode() + '）'"
    )
    public ApiResponse<StationVO> create(@RequestBody StationCreateRequest req) {
        return ApiResponse.ok(stationService.createStation(req));
    }

    @PutMapping("/stations/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(
            action = "UPDATE_STATION",
            target = "'更新卡口 #' + #id + ' ' + #result.data?.stationName() + '（' + #result.data?.stationCode() + '）'"
    )
    public ApiResponse<StationVO> update(@PathVariable Long id,
                                         @RequestBody StationUpdateRequest body) {
        return stationService.updateStation(id, body)
                .map(ApiResponse::ok)
                .orElseGet(() -> ApiResponse.fail(404, "卡口不存在"));
    }

    @DeleteMapping("/stations/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(
            action = "DELETE_STATION",
            target = "'删除卡口 #' + #id"
    )
    public ApiResponse<Void> delete(@PathVariable Long id) {
        return stationService.deleteStation(id)
                ? ApiResponse.ok(null)
                : ApiResponse.fail(404, "卡口不存在");
    }

    @GetMapping("/stations/{id}/history")
    public ApiResponse<List<StationHistoryRecordVO>> history(@PathVariable Long id,
                                                             @RequestParam(defaultValue = "96") int limit) {
        return ApiResponse.ok(stationService.getStationHistory(id, limit));
    }

    @GetMapping("/records/import-template")
    public ResponseEntity<byte[]> downloadImportTemplate() throws IOException {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"traffic_import_template.csv\"")
                .contentType(TEXT_CSV_UTF8)
                .body(stationService.buildImportTemplateCsv());
    }

    @PostMapping("/records/import-csv")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(
            action = "IMPORT_CSV",
            target = "'导入 ' + (#file?.originalFilename != null ? #file.originalFilename : 'upload.csv') + '：成功 ' + #result.data?.imported() + ' 条，跳过 ' + #result.data?.skipped() + ' 条，失败 ' + #result.data?.failedRows()?.size() + ' 条，触发预警 ' + #result.data?.alertsCreated() + ' 条'"
    )
    public ApiResponse<CsvImportResultVO> importCsv(@RequestParam("file") MultipartFile file) throws IOException {
        return ApiResponse.ok(stationService.importCsv(file));
    }

    /**
     * 向后兼容静态入口：供 TrafficIngestService / TrafficSimulatorService 及既有单测调用。
     */
    public static int evaluateCongestionLevel(int flow, BigDecimal speed, int flowThreshold, BigDecimal speedThreshold) {
        return StationService.evaluateCongestionLevel(flow, speed, flowThreshold, speedThreshold);
    }
}
