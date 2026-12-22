package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.client.PythonPredictClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.PredictionTask;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.PredictionTaskMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Tag(name = "4. 短时交通流量预测与评估", description = "单模型/三模型时空对比预测与历史评估记录")
@RestController
@RequestMapping("/api/v1/predictions")
public class PredictionController {
    private static final int HISTORY_QUERY_LIMIT = 192;

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final PredictionTaskMapper taskMapper;
    private final CongestionAlertMapper alertMapper;
    private final PythonPredictClient predictClient;
    private final ObjectMapper objectMapper;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;

    public PredictionController(RoadStationMapper stationMapper, TrafficRecordMapper recordMapper,
                                PredictionTaskMapper taskMapper, CongestionAlertMapper alertMapper,
                                PythonPredictClient predictClient, ObjectMapper objectMapper,
                                CacheAndLockService cacheAndLockService, AlertEventBus alertEventBus) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.taskMapper = taskMapper;
        this.alertMapper = alertMapper;
        this.predictClient = predictClient;
        this.objectMapper = objectMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
    }

    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 20, windowSeconds = 60, key = "predictions:run")
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run(@Valid @RequestBody RunPredictReq req, Authentication auth) throws Exception {
        RoadStation station = stationMapper.selectById(req.stationId());
        if (station == null) return ApiResponse.fail(404, "目标卡口不存在");

        List<TrafficRecord> rows = recordMapper.selectList(
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, station.getId())
                        .orderByDesc(TrafficRecord::getRecordTime)
                        .last("LIMIT " + HISTORY_QUERY_LIMIT));
        if (rows.size() < 4) return ApiResponse.fail(400, "该卡口历史数据不足，请先导入流量记录");
        Collections.reverse(rows);

        List<Map<String, Object>> histPayload = buildHistoryPayload(rows);

        String modelName = req.modelName() == null ? "MLP_NN" : req.modelName();
        PythonPredictClient.PredictResult res = predictClient.predict(station.getId(), modelName, req.horizonSteps(), histPayload);

        JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        PredictionTask task = new PredictionTask();
        task.setStationId(station.getId());
        task.setUserId(user.userId());
        task.setModelName(res.modelUsed());
        task.setHorizonSteps(req.horizonSteps());
        task.setPredictedSeries(objectMapper.writeValueAsString(res.predictedSeries()));
        task.setMae(BigDecimal.valueOf(res.mae()));
        task.setRmse(BigDecimal.valueOf(res.rmse()));
        task.setMape(BigDecimal.valueOf(res.mape()));
        taskMapper.insert(task);

        int peakFlow = res.predictedSeries().stream()
                .mapToInt(p -> ((Number) p.get("flow")).intValue())
                .max().orElse(0);
        String peakTime = res.predictedSeries().stream()
                .filter(p -> ((Number) p.get("flow")).intValue() == peakFlow)
                .map(p -> String.valueOf(p.get("time")))
                .findFirst().orElse("");

        boolean alertTriggered = peakFlow > station.getFlowThreshold();
        Long alertId = null;
        boolean duplicateDetected = false;
        Long existingAlertId = null;
        String existingAlertTime = null;
        if (alertTriggered && Boolean.TRUE.equals(req.autoAlert())) {
            String msg = String.format("%s 模型预测 %s 流量将达 %d 辆/h，超出警戒阈值 %d 辆/h。",
                    res.modelUsed(), peakTime, peakFlow, station.getFlowThreshold());
            AlertCheckResult check = tryCreatePredictedAlert(
                    station, task.getId(), peakFlow, station.getFlowThreshold(), msg);
            alertId = check.alertId();
            duplicateDetected = check.duplicateDetected();
            existingAlertId = check.existingAlertId();
            existingAlertTime = check.existingAlertTime();
        }

        // 返回最近 16 个历史点用于前端拼接画图
        List<Map<String, Object>> recentHist = new ArrayList<>();
        int startIdx = Math.max(0, rows.size() - 16);
        DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
        for (int i = startIdx; i < rows.size(); i++) {
            recentHist.add(Map.of("time", rows.get(i).getRecordTime().format(hm), "flow", rows.get(i).getFlowCount()));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", task.getId());
        data.put("stationId", station.getId());
        data.put("stationName", station.getStationName());
        data.put("modelName", res.modelUsed());
        data.put("fallback", res.fallback());
        data.put("threshold", station.getFlowThreshold());
        data.put("recentHistory", recentHist);
        data.put("predictedSeries", res.predictedSeries());
        data.put("peakFlow", peakFlow);
        data.put("peakTime", peakTime);
        data.put("metrics", Map.of("mae", res.mae(), "rmse", res.rmse(), "mape", res.mape()));
        data.put("alertTriggered", alertTriggered);
        data.put("alertId", alertId);
        data.put("duplicateDetected", duplicateDetected);
        data.put("existingAlertId", existingAlertId);
        data.put("existingAlertTime", existingAlertTime);
        return ApiResponse.ok(data);
    }

    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 20, windowSeconds = 60, key = "predictions:compare")
    @PostMapping("/compare")
    public ApiResponse<Map<String, Object>> compare(@Valid @RequestBody ComparePredictReq req, Authentication auth) throws Exception {
        RoadStation station = stationMapper.selectById(req.stationId());
        if (station == null) return ApiResponse.fail(404, "目标卡口不存在");

        List<TrafficRecord> rows = recordMapper.selectList(
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, station.getId())
                        .orderByDesc(TrafficRecord::getRecordTime)
                        .last("LIMIT " + HISTORY_QUERY_LIMIT));
        if (rows.size() < 4) return ApiResponse.fail(400, "该卡口历史数据不足，请先导入流量记录");
        Collections.reverse(rows);

        List<Map<String, Object>> histPayload = buildHistoryPayload(rows);

        // 批量查询同区域其他活跃卡口的最新流量作为空间邻域特征（避免逐站 N+1 查询）
        List<Double> neighborFlows = new ArrayList<>();
        if (station.getDistrict() != null && !station.getDistrict().isBlank()) {
            List<RoadStation> siblings = stationMapper.selectList(
                    new LambdaQueryWrapper<RoadStation>()
                            .eq(RoadStation::getStatus, 1)
                            .eq(RoadStation::getDistrict, station.getDistrict())
                            .ne(RoadStation::getId, station.getId()));
            if (siblings != null && !siblings.isEmpty()) {
                Set<Long> siblingIds = new HashSet<>();
                for (RoadStation sib : siblings) {
                    if (sib.getId() != null) {
                        siblingIds.add(sib.getId());
                    }
                }
                List<TrafficRecord> latestAll = recordMapper.selectLatestForEnabledStations();
                if (latestAll != null) {
                    for (TrafficRecord latest : latestAll) {
                        if (latest != null
                                && siblingIds.contains(latest.getStationId())
                                && latest.getFlowCount() != null) {
                            neighborFlows.add(latest.getFlowCount().doubleValue());
                        }
                    }
                }
            }
        }

        PythonPredictClient.CompareModelsResult res = predictClient.predictCompareModels(
                station.getId(), req.horizonSteps(), histPayload, neighborFlows);
        PythonPredictClient.ModelOutput stGru = res.stGru();
        PythonPredictClient.ModelOutput mlp = res.mlpNn();
        PythonPredictClient.ModelOutput ewma = res.ewma();
        String stGruModelUsed = (res.stGruModelUsed() != null && !res.stGruModelUsed().isBlank())
                ? res.stGruModelUsed()
                : (res.fallback() ? "MLP_NN_FALLBACK" : "MLP_NN");
        boolean dlModelReady = !res.fallback() && res.dlModelReady();

        boolean useStGruAsPrimary = !res.fallback()
                && "ST_GRU".equals(stGruModelUsed)
                && stGru != null
                && stGru.predictedSeries() != null
                && !stGru.predictedSeries().isEmpty();
        String primaryModelName = res.fallback()
                ? "MLP_NN_FALLBACK"
                : (useStGruAsPrimary ? "ST_GRU" : "MLP_NN");
        PythonPredictClient.ModelOutput primaryOutput = useStGruAsPrimary ? stGru : mlp;

        JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        PredictionTask task = new PredictionTask();
        task.setStationId(station.getId());
        task.setUserId(user.userId());
        task.setModelName(primaryModelName);
        task.setHorizonSteps(req.horizonSteps());
        task.setPredictedSeries(objectMapper.writeValueAsString(primaryOutput.predictedSeries()));
        task.setMae(BigDecimal.valueOf(primaryOutput.mae()));
        task.setRmse(BigDecimal.valueOf(primaryOutput.rmse()));
        task.setMape(BigDecimal.valueOf(primaryOutput.mape()));
        taskMapper.insert(task);

        int peakFlow = primaryOutput.predictedSeries().stream()
                .mapToInt(p -> ((Number) p.get("flow")).intValue())
                .max().orElse(0);
        String peakTime = primaryOutput.predictedSeries().stream()
                .filter(p -> ((Number) p.get("flow")).intValue() == peakFlow)
                .map(p -> String.valueOf(p.get("time")))
                .findFirst().orElse("");

        int threshold = station.getFlowThreshold() != null ? station.getFlowThreshold() : 1200;
        boolean alertTriggered = peakFlow > threshold;
        Long alertId = null;
        boolean duplicateDetected = false;
        Long existingAlertId = null;
        String existingAlertTime = null;
        if (alertTriggered && Boolean.TRUE.equals(req.autoAlert())) {
            String msg = String.format("%s 三模型对比预测 %s 流量峰值将达 %d 辆/h，超出警戒阈值 %d 辆/h。",
                    task.getModelName(), peakTime, peakFlow, threshold);
            AlertCheckResult check = tryCreatePredictedAlert(
                    station, task.getId(), peakFlow, threshold, msg);
            alertId = check.alertId();
            duplicateDetected = check.duplicateDetected();
            existingAlertId = check.existingAlertId();
            existingAlertTime = check.existingAlertTime();
        }

        List<Map<String, Object>> recentHist = new ArrayList<>();
        int startIdx = Math.max(0, rows.size() - 16);
        DateTimeFormatter hm = DateTimeFormatter.ofPattern("HH:mm");
        for (int i = startIdx; i < rows.size(); i++) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("time", rows.get(i).getRecordTime().format(hm));
            point.put("flow", rows.get(i).getFlowCount());
            recentHist.add(point);
        }

        Map<String, Object> stGruMap = toModelResultMap(stGru != null ? stGru : mlp);
        Map<String, Object> mlpMap = toModelResultMap(mlp);
        Map<String, Object> ewmaMap = toModelResultMap(ewma);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", task.getId());
        data.put("stationId", station.getId());
        data.put("stationName", station.getStationName());
        data.put("modelName", task.getModelName());
        data.put("threshold", threshold);
        data.put("recentHistory", recentHist);
        data.put("stGru", stGruMap);
        data.put("stGruModelUsed", stGruModelUsed);
        data.put("dlModelReady", dlModelReady);
        data.put("mlpNn", mlpMap);
        data.put("ewma", ewmaMap);
        data.put("peakFlow", peakFlow);
        data.put("peakTime", peakTime);
        data.put("alertTriggered", alertTriggered);
        data.put("alertId", alertId);
        data.put("duplicateDetected", duplicateDetected);
        data.put("existingAlertId", existingAlertId);
        data.put("existingAlertTime", existingAlertTime);
        data.put("fallback", res.fallback());
        return ApiResponse.ok(data);
    }

    private Map<String, Object> toModelResultMap(PythonPredictClient.ModelOutput output) {
        Map<String, Object> modelMap = new LinkedHashMap<>();
        modelMap.put("predictedSeries", output != null && output.predictedSeries() != null ? output.predictedSeries() : List.of());
        double mae = output != null ? output.mae() : 0.0;
        double rmse = output != null ? output.rmse() : 0.0;
        double mape = output != null ? output.mape() : 0.0;
        modelMap.put("metrics", Map.of("mae", mae, "rmse", rmse, "mape", mape));
        return modelMap;
    }

    /**
     * 组装发往 Python 预测服务的历史序列。
     * avg_speed / occupancy 在库表中默认值为 0.00，0 或负值视为"未采集"而非真实拥堵，直接省略字段；
     * 占有率截断到 [0, 100]，避免个别脏数据触发 Python 端 422 导致整批请求降级。
     */
    static List<Map<String, Object>> buildHistoryPayload(List<TrafficRecord> rows) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<Map<String, Object>> histPayload = new ArrayList<>(rows.size());
        for (TrafficRecord r : rows) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("time", r.getRecordTime().format(fmt));
            point.put("flow", r.getFlowCount());
            if (r.getAvgSpeed() != null && r.getAvgSpeed().doubleValue() > 0) {
                point.put("speed", r.getAvgSpeed().doubleValue());
            }
            if (r.getOccupancy() != null && r.getOccupancy().doubleValue() > 0) {
                point.put("occupancy", Math.min(100.0, r.getOccupancy().doubleValue()));
            }
            histPayload.add(point);
        }
        return histPayload;
    }

    /**
     * 重复工单检测：若同一卡口已存在“待处理(status=0)”的前瞻预警，不静默合并也不直接建单，
     * 而是返回 duplicateDetected=true 交由前端弹窗请用户确认是否仍要继续创建新工单。
     */
    private AlertCheckResult tryCreatePredictedAlert(
            RoadStation station, Long predictionId, int peakFlow, int threshold, String message) {
        CongestionAlert existing = alertMapper.selectOne(
                new LambdaQueryWrapper<CongestionAlert>()
                        .eq(CongestionAlert::getStationId, station.getId())
                        .eq(CongestionAlert::getAlertType, "PREDICTED")
                        .eq(CongestionAlert::getStatus, 0)
                        .orderByDesc(CongestionAlert::getCreatedAt)
                        .last("LIMIT 1"));
        if (existing != null) {
            String createdStr = existing.getCreatedAt() != null ? existing.getCreatedAt().toString() : "";
            return new AlertCheckResult(null, true, existing.getId(), createdStr);
        }
        int severity = peakFlow > threshold * 1.2 ? 2 : 1;
        CongestionAlert alert = new CongestionAlert();
        alert.setStationId(station.getId());
        alert.setPredictionId(predictionId);
        alert.setAlertType("PREDICTED");
        alert.setSeverity(severity);
        alert.setMessage(message);
        alert.setStatus(0);
        alertMapper.insert(alert);
        cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY);
        alertEventBus.publishAlertEvent("ALERT_CREATED", alert.getId(), station.getId(), station.getStationName(), message);
        return new AlertCheckResult(alert.getId(), false, null, null);
    }

    private record AlertCheckResult(Long alertId, boolean duplicateDetected, Long existingAlertId, String existingAlertTime) {}

    @GetMapping("/history")
    public ApiResponse<List<PredictionTask>> history(@RequestParam(required = false) Long stationId) {
        LambdaQueryWrapper<PredictionTask> qw = new LambdaQueryWrapper<>();
        if (stationId != null) qw.eq(PredictionTask::getStationId, stationId);
        qw.orderByDesc(PredictionTask::getCreatedAt).last("LIMIT 20");
        return ApiResponse.ok(taskMapper.selectList(qw));
    }

    public record RunPredictReq(
            @NotNull Long stationId,
            String modelName,
            @Min(1) @Max(24) int horizonSteps,
            Boolean autoAlert
    ) {}

    public record ComparePredictReq(
            @NotNull Long stationId,
            @Min(1) @Max(24) int horizonSteps,
            Boolean autoAlert
    ) {}
}
