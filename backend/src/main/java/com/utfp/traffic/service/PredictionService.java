package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.client.PythonPredictClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.dto.prediction.ComparePredictRequest;
import com.utfp.traffic.dto.prediction.RunPredictRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.PredictionTask;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.PredictionTaskMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.prediction.ComparePredictVO;
import com.utfp.traffic.vo.prediction.MetricsVO;
import com.utfp.traffic.vo.prediction.ModelOutputVO;
import com.utfp.traffic.vo.prediction.PredictPointVO;
import com.utfp.traffic.vo.prediction.RunPredictVO;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 短时交通流量预测领域服务。
 *
 * <p>职责边界与事务控制：</p>
 * <ul>
 *   <li>全部 Top-N 查询统一使用 {@code Page.of(1, N, false)}，不使用手写 SQL LIMIT 拼接且不触发额外 {@code COUNT(*)}。</li>
 *   <li>外部 Python HTTP 调用、缓存驱逐与事件推送均置于数据库事务之外。</li>
 *   <li>{@code taskMapper.insert}、前瞻预警查重与 {@code alertMapper.insert} 通过 {@link TransactionTemplate}
 *       封装在同一短事务内原子提交，彻底规避同类 {@code this.} 自调用导致 {@code @Transactional} 失效的问题。</li>
 * </ul>
 */
@Service
public class PredictionService {
    private static final int HISTORY_QUERY_LIMIT = 192;
    private static final int RECENT_HISTORY_LIMIT = 16;
    private static final int HISTORY_TASK_LIMIT = 20;
    private static final int DEFAULT_FLOW_THRESHOLD = 1200;
    private static final DateTimeFormatter FULL_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final PredictionTaskMapper taskMapper;
    private final CongestionAlertMapper alertMapper;
    private final PythonPredictClient predictClient;
    private final ObjectMapper objectMapper;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public PredictionService(RoadStationMapper stationMapper,
                             TrafficRecordMapper recordMapper,
                             PredictionTaskMapper taskMapper,
                             CongestionAlertMapper alertMapper,
                             PythonPredictClient predictClient,
                             ObjectMapper objectMapper,
                             CacheAndLockService cacheAndLockService,
                             AlertEventBus alertEventBus,
                             ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this(stationMapper, recordMapper, taskMapper, alertMapper, predictClient, objectMapper,
                cacheAndLockService, alertEventBus,
                txManagerProvider == null ? null : txManagerProvider.getIfAvailable());
    }

    public PredictionService(RoadStationMapper stationMapper,
                             TrafficRecordMapper recordMapper,
                             PredictionTaskMapper taskMapper,
                             CongestionAlertMapper alertMapper,
                             PythonPredictClient predictClient,
                             ObjectMapper objectMapper,
                             CacheAndLockService cacheAndLockService,
                             AlertEventBus alertEventBus,
                             PlatformTransactionManager transactionManager) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.taskMapper = taskMapper;
        this.alertMapper = alertMapper;
        this.predictClient = predictClient;
        this.objectMapper = objectMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.transactionTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
    }

    public ApiResponse<RunPredictVO> run(RunPredictRequest req, Long userId) {
        RoadStation station = stationMapper.selectById(req.stationId());
        if (station == null) {
            return ApiResponse.fail(404, "目标卡口不存在");
        }

        List<TrafficRecord> rows = loadRecentRecordsAsc(station.getId());
        if (rows.size() < 4) {
            return ApiResponse.fail(400, "该卡口历史数据不足，请先导入流量记录");
        }

        List<Map<String, Object>> histPayload = buildHistoryPayload(rows);
        // 外部 Python HTTP 调用严格置于事务外
        PythonPredictClient.PredictResult res = predictClient.predict(
                station.getId(), req.resolvedModelName(), req.horizonSteps(), histPayload);

        List<PredictPointVO> predictedSeries = PredictPointVO.fromList(res.predictedSeries());
        PeakSummary peak = extractPeak(predictedSeries);
        int threshold = resolveThreshold(station);
        boolean alertTriggered = peak.flow() > threshold;
        String alertMsg = alertTriggered && req.shouldAutoAlert()
                ? String.format("%s 模型预测 %s 流量将达 %d 辆/h，超出警戒阈值 %d 辆/h。",
                        res.modelUsed(), peak.time(), peak.flow(), threshold)
                : null;

        PredictionTask task = buildTask(
                station.getId(), userId, res.modelUsed(), req.horizonSteps(),
                serializeSeries(predictedSeries), res.mae(), res.rmse(), res.mape());

        PersistedOutcome outcome = persistTaskAndOptionalAlert(
                task, station, alertTriggered && req.shouldAutoAlert(), peak.flow(), threshold, alertMsg);

        // 缓存驱逐与事件广播置于事务提交后执行
        notifyIfAlertCreated(station, outcome);

        RunPredictVO vo = RunPredictVO.from(
                outcome.taskId(),
                station,
                res.modelUsed(),
                res.fallback(),
                threshold,
                buildRecentHistory(rows),
                predictedSeries,
                peak.flow(),
                peak.time(),
                MetricsVO.from(res.mae(), res.rmse(), res.mape()),
                alertTriggered,
                outcome.alertId(),
                outcome.duplicateDetected(),
                outcome.existingAlertId(),
                outcome.existingAlertTime()
        );
        return ApiResponse.ok(vo);
    }

    public ApiResponse<ComparePredictVO> compare(ComparePredictRequest req, Long userId) {
        RoadStation station = stationMapper.selectById(req.stationId());
        if (station == null) {
            return ApiResponse.fail(404, "目标卡口不存在");
        }

        List<TrafficRecord> rows = loadRecentRecordsAsc(station.getId());
        if (rows.size() < 4) {
            return ApiResponse.fail(400, "该卡口历史数据不足，请先导入流量记录");
        }

        List<Map<String, Object>> histPayload = buildHistoryPayload(rows);
        List<Double> neighborFlows = loadNeighborFlows(station);

        // 外部 Python HTTP 调用严格置于事务外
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

        List<PredictPointVO> primarySeries = PredictPointVO.fromList(primaryOutput.predictedSeries());
        PeakSummary peak = extractPeak(primarySeries);
        int threshold = resolveThreshold(station);
        boolean alertTriggered = peak.flow() > threshold;
        String alertMsg = alertTriggered && req.shouldAutoAlert()
                ? String.format("%s 三模型对比预测 %s 流量峰值将达 %d 辆/h，超出警戒阈值 %d 辆/h。",
                        primaryModelName, peak.time(), peak.flow(), threshold)
                : null;

        PredictionTask task = buildTask(
                station.getId(), userId, primaryModelName, req.horizonSteps(),
                serializeSeries(primarySeries), primaryOutput.mae(), primaryOutput.rmse(), primaryOutput.mape());

        PersistedOutcome outcome = persistTaskAndOptionalAlert(
                task, station, alertTriggered && req.shouldAutoAlert(), peak.flow(), threshold, alertMsg);

        // 缓存驱逐与事件广播置于事务提交后执行
        notifyIfAlertCreated(station, outcome);

        ComparePredictVO vo = ComparePredictVO.from(
                outcome.taskId(),
                station,
                primaryModelName,
                threshold,
                buildRecentHistory(rows),
                ModelOutputVO.from(stGru != null ? stGru : mlp),
                stGruModelUsed,
                dlModelReady,
                ModelOutputVO.from(mlp),
                ModelOutputVO.from(ewma),
                peak.flow(),
                peak.time(),
                alertTriggered,
                outcome.alertId(),
                outcome.duplicateDetected(),
                outcome.existingAlertId(),
                outcome.existingAlertTime(),
                res.fallback()
        );
        return ApiResponse.ok(vo);
    }

    public List<PredictionTask> history(Long stationId) {
        LambdaQueryWrapper<PredictionTask> qw = new LambdaQueryWrapper<>();
        if (stationId != null) {
            qw.eq(PredictionTask::getStationId, stationId);
        }
        qw.orderByDesc(PredictionTask::getCreatedAt);
        Page<PredictionTask> page = taskMapper.selectPage(Page.of(1, HISTORY_TASK_LIMIT, false), qw);
        return (page == null || page.getRecords() == null) ? List.of() : page.getRecords();
    }

    /**
     * 组装发往 Python 预测服务的历史序列。
     * avg_speed / occupancy 在库表中默认值为 0.00，0 或负值视为"未采集"而非真实拥堵，直接省略字段；
     * 占有率截断到 [0, 100]，避免个别脏数据触发 Python 端 422 导致整批请求降级。
     */
    public static List<Map<String, Object>> buildHistoryPayload(List<TrafficRecord> rows) {
        List<Map<String, Object>> histPayload = new ArrayList<>(rows.size());
        for (TrafficRecord r : rows) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("time", r.getRecordTime().format(FULL_FMT));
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

    private List<TrafficRecord> loadRecentRecordsAsc(Long stationId) {
        Page<TrafficRecord> page = recordMapper.selectPage(
                Page.of(1, HISTORY_QUERY_LIMIT, false),
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, stationId)
                        .orderByDesc(TrafficRecord::getRecordTime)
        );
        if (page == null || page.getRecords() == null || page.getRecords().isEmpty()) {
            return List.of();
        }
        List<TrafficRecord> rows = new ArrayList<>(page.getRecords());
        Collections.reverse(rows);
        return rows;
    }

    private List<Double> loadNeighborFlows(RoadStation station) {
        List<Double> neighborFlows = new ArrayList<>();
        if (station.getDistrict() == null || station.getDistrict().isBlank()) {
            return neighborFlows;
        }
        List<RoadStation> siblings = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>()
                        .eq(RoadStation::getStatus, 1)
                        .eq(RoadStation::getDistrict, station.getDistrict())
                        .ne(RoadStation::getId, station.getId()));
        if (siblings == null || siblings.isEmpty()) {
            return neighborFlows;
        }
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
        return neighborFlows;
    }

    private PersistedOutcome persistTaskAndOptionalAlert(PredictionTask task,
                                                         RoadStation station,
                                                         boolean createAlertIfNeeded,
                                                         int peakFlow,
                                                         int threshold,
                                                         String alertMessage) {
        return executeInTransaction(() -> {
            taskMapper.insert(task);
            if (!createAlertIfNeeded) {
                return new PersistedOutcome(task.getId(), null, false, null, null, null);
            }
            CongestionAlert existing = findLatestPendingPredictedAlert(station.getId());
            if (existing != null) {
                String createdStr = existing.getCreatedAt() != null ? existing.getCreatedAt().toString() : "";
                return new PersistedOutcome(task.getId(), null, true, existing.getId(), createdStr, null);
            }
            int severity = peakFlow > threshold * 1.2 ? 2 : 1;
            CongestionAlert alert = new CongestionAlert();
            alert.setStationId(station.getId());
            alert.setPredictionId(task.getId());
            alert.setAlertType("PREDICTED");
            alert.setSeverity(severity);
            alert.setMessage(alertMessage);
            alert.setStatus(0);
            alertMapper.insert(alert);
            return new PersistedOutcome(task.getId(), alert.getId(), false, null, null, alertMessage);
        });
    }

    private CongestionAlert findLatestPendingPredictedAlert(Long stationId) {
        Page<CongestionAlert> page = alertMapper.selectPage(
                Page.of(1, 1, false),
                new LambdaQueryWrapper<CongestionAlert>()
                        .eq(CongestionAlert::getStationId, stationId)
                        .eq(CongestionAlert::getAlertType, "PREDICTED")
                        .eq(CongestionAlert::getStatus, 0)
                        .orderByDesc(CongestionAlert::getCreatedAt)
        );
        if (page == null || page.getRecords() == null || page.getRecords().isEmpty()) {
            return null;
        }
        return page.getRecords().get(0);
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate == null) {
            return action.get();
        }
        return transactionTemplate.execute(status -> action.get());
    }

    private void notifyIfAlertCreated(RoadStation station, PersistedOutcome outcome) {
        if (outcome.alertId() == null) {
            return;
        }
        cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY);
        alertEventBus.publishAlertEvent(
                "ALERT_CREATED",
                outcome.alertId(),
                station.getId(),
                station.getStationName(),
                outcome.alertMessage()
        );
    }

    private PredictionTask buildTask(Long stationId,
                                     Long userId,
                                     String modelName,
                                     int horizonSteps,
                                     String serializedSeries,
                                     double mae,
                                     double rmse,
                                     double mape) {
        PredictionTask task = new PredictionTask();
        task.setStationId(stationId);
        task.setUserId(userId);
        task.setModelName(modelName);
        task.setHorizonSteps(horizonSteps);
        task.setPredictedSeries(serializedSeries);
        task.setMae(BigDecimal.valueOf(mae));
        task.setRmse(BigDecimal.valueOf(rmse));
        task.setMape(BigDecimal.valueOf(mape));
        return task;
    }

    private String serializeSeries(List<PredictPointVO> series) {
        try {
            return objectMapper.writeValueAsString(series);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化预测结果序列失败", ex);
        }
    }

    private PeakSummary extractPeak(List<PredictPointVO> series) {
        int peakFlow = series.stream()
                .mapToInt(PredictPointVO::flow)
                .max()
                .orElse(0);
        String peakTime = series.stream()
                .filter(p -> p.flow() == peakFlow)
                .map(PredictPointVO::time)
                .findFirst()
                .orElse("");
        return new PeakSummary(peakFlow, peakTime);
    }

    private List<PredictPointVO> buildRecentHistory(List<TrafficRecord> rows) {
        int startIdx = Math.max(0, rows.size() - RECENT_HISTORY_LIMIT);
        List<PredictPointVO> recentHist = new ArrayList<>(rows.size() - startIdx);
        for (int i = startIdx; i < rows.size(); i++) {
            recentHist.add(PredictPointVO.fromRecord(rows.get(i), HM_FMT));
        }
        return recentHist;
    }

    private int resolveThreshold(RoadStation station) {
        return station.getFlowThreshold() != null ? station.getFlowThreshold() : DEFAULT_FLOW_THRESHOLD;
    }

    private record PeakSummary(int flow, String time) {}

    private record PersistedOutcome(
            Long taskId,
            Long alertId,
            boolean duplicateDetected,
            Long existingAlertId,
            String existingAlertTime,
            String alertMessage
    ) {}
}
