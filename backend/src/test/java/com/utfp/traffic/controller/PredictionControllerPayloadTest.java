package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.client.PythonPredictClient;
import com.utfp.traffic.common.ApiResponse;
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
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.PredictionService;
import com.utfp.traffic.vo.prediction.ComparePredictVO;
import com.utfp.traffic.vo.prediction.RunPredictVO;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PredictionControllerPayloadTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        if (TableInfoHelper.getTableInfo(RoadStation.class) == null) {
            TableInfoHelper.initTableInfo(assistant, RoadStation.class);
        }
        if (TableInfoHelper.getTableInfo(TrafficRecord.class) == null) {
            TableInfoHelper.initTableInfo(assistant, TrafficRecord.class);
        }
        if (TableInfoHelper.getTableInfo(CongestionAlert.class) == null) {
            TableInfoHelper.initTableInfo(assistant, CongestionAlert.class);
        }
        if (TableInfoHelper.getTableInfo(PredictionTask.class) == null) {
            TableInfoHelper.initTableInfo(assistant, PredictionTask.class);
        }
    }

    @Test
    void buildHistoryPayload_omitsZeroOrNegativeSpeedAndOccupancy_andClampsOccupancy() {
        TrafficRecord missingDefault = new TrafficRecord();
        missingDefault.setRecordTime(LocalDateTime.of(2026, 12, 22, 8, 0, 0));
        missingDefault.setFlowCount(1200);
        missingDefault.setAvgSpeed(BigDecimal.ZERO);
        missingDefault.setOccupancy(BigDecimal.ZERO);

        TrafficRecord negativeAndDirty = new TrafficRecord();
        negativeAndDirty.setRecordTime(LocalDateTime.of(2026, 12, 22, 8, 15, 0));
        negativeAndDirty.setFlowCount(1350);
        negativeAndDirty.setAvgSpeed(new BigDecimal("-5.00"));
        negativeAndDirty.setOccupancy(new BigDecimal("145.50"));

        TrafficRecord normal = new TrafficRecord();
        normal.setRecordTime(LocalDateTime.of(2026, 12, 22, 8, 30, 0));
        normal.setFlowCount(1100);
        normal.setAvgSpeed(new BigDecimal("32.50"));
        normal.setOccupancy(new BigDecimal("48.20"));

        List<Map<String, Object>> payload = PredictionService.buildHistoryPayload(
                List.of(missingDefault, negativeAndDirty, normal)
        );

        assertEquals(3, payload.size());

        Map<String, Object> p0 = payload.get(0);
        assertEquals("2026-12-22 08:00:00", p0.get("time"));
        assertEquals(1200, p0.get("flow"));
        assertFalse(p0.containsKey("speed"));
        assertFalse(p0.containsKey("occupancy"));

        Map<String, Object> p1 = payload.get(1);
        assertFalse(p1.containsKey("speed"));
        assertEquals(100.0, p1.get("occupancy"));

        Map<String, Object> p2 = payload.get(2);
        assertEquals(32.5, p2.get("speed"));
        assertEquals(48.2, p2.get("occupancy"));
    }

    @Test
    void compare_persistsStGruAndUsesStGruPeakWhenDlModelReady() throws Exception {
        PythonPredictClient.ModelOutput stGru = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1290), Map.of("time", "10:30", "flow", 1380)),
                22.5, 31.0, 2.8);
        PythonPredictClient.ModelOutput mlp = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1150), Map.of("time", "10:30", "flow", 1120)),
                36.0, 48.0, 4.5);
        PythonPredictClient.ModelOutput ewma = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1090), Map.of("time", "10:30", "flow", 1100)),
                55.0, 70.0, 7.2);
        CompareTestFixture f = new CompareTestFixture(1200,
                new PythonPredictClient.CompareModelsResult(stGru, "ST_GRU", mlp, ewma, true, false, 24),
                null);

        ApiResponse<ComparePredictVO> resp = f.controller.compare(
                ComparePredictRequest.from(1L, 2, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(1, f.predictClient.compareModelsCalls);
        ComparePredictVO data = resp.getData();
        assertNotNull(data);
        assertEquals("ST_GRU", data.modelName());
        assertEquals("ST_GRU", data.stGruModelUsed());
        assertTrue(data.dlModelReady());
        assertFalse(data.fallback());
        assertEquals(1380, data.peakFlow());
        assertEquals("10:30", data.peakTime());
        assertTrue(data.alertTriggered());
        assertEquals(202L, data.alertId());
        assertEquals(2, data.stGru().predictedSeries().size());
        assertNotNull(data.mlpNn());
        assertNotNull(data.ewma());

        // 严格校验 JSON 契约字段名 100% 兼容
        JsonNode json = objectMapper.valueToTree(data);
        for (String field : List.of(
                "taskId", "stationId", "stationName", "modelName", "threshold", "recentHistory",
                "stGru", "stGruModelUsed", "dlModelReady", "mlpNn", "ewma",
                "peakFlow", "peakTime", "alertTriggered", "alertId",
                "duplicateDetected", "existingAlertId", "existingAlertTime", "fallback")) {
            assertTrue(json.has(field), "ComparePredictVO JSON must contain field: " + field);
        }

        ArgumentCaptor<PredictionTask> taskCaptor = ArgumentCaptor.forClass(PredictionTask.class);
        verify(f.taskMapper, times(1)).insert(taskCaptor.capture());
        PredictionTask savedTask = taskCaptor.getValue();
        assertEquals("ST_GRU", savedTask.getModelName());
        assertEquals(0, BigDecimal.valueOf(22.5).compareTo(savedTask.getMae()));
        assertEquals(0, BigDecimal.valueOf(31.0).compareTo(savedTask.getRmse()));
        assertEquals(0, BigDecimal.valueOf(2.8).compareTo(savedTask.getMape()));
        assertTrue(savedTask.getPredictedSeries().contains("1380"));

        ArgumentCaptor<CongestionAlert> alertCaptor = ArgumentCaptor.forClass(CongestionAlert.class);
        verify(f.alertMapper, times(1)).insert(alertCaptor.capture());
        assertTrue(alertCaptor.getValue().getMessage().contains("ST_GRU"));
        assertTrue(alertCaptor.getValue().getMessage().contains("三模型对比预测"));
        assertTrue(alertCaptor.getValue().getMessage().contains("1380"));
        assertEquals(1, f.alertEventBus.publishedCount);
    }

    @Test
    void compare_persistsMlpNnAndUsesMlpPeakWhenStGruInternallyFallsBack() {
        PythonPredictClient.ModelOutput stGruFallback = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1410), Map.of("time", "10:30", "flow", 1420)),
                40.0, 52.0, 5.1);
        PythonPredictClient.ModelOutput mlp = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1260), Map.of("time", "10:30", "flow", 1210)),
                34.2, 45.6, 4.1);
        PythonPredictClient.ModelOutput ewma = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1090), Map.of("time", "10:30", "flow", 1105)),
                58.0, 72.0, 7.5);
        CompareTestFixture f = new CompareTestFixture(1200,
                new PythonPredictClient.CompareModelsResult(stGruFallback, "MLP_NN", mlp, ewma, false, false, 16),
                null);

        ApiResponse<ComparePredictVO> resp = f.controller.compare(
                ComparePredictRequest.from(1L, 2, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(1, f.predictClient.compareModelsCalls);
        ComparePredictVO data = resp.getData();
        assertEquals("MLP_NN", data.modelName());
        assertEquals("MLP_NN", data.stGruModelUsed());
        assertFalse(data.dlModelReady());
        assertFalse(data.fallback());
        assertEquals(1260, data.peakFlow());
        assertEquals("10:15", data.peakTime());
        assertTrue(data.alertTriggered());

        ArgumentCaptor<PredictionTask> taskCaptor = ArgumentCaptor.forClass(PredictionTask.class);
        verify(f.taskMapper, times(1)).insert(taskCaptor.capture());
        PredictionTask savedTask = taskCaptor.getValue();
        assertEquals("MLP_NN", savedTask.getModelName());
        assertEquals(0, BigDecimal.valueOf(34.2).compareTo(savedTask.getMae()));
        assertEquals(0, BigDecimal.valueOf(45.6).compareTo(savedTask.getRmse()));
        assertEquals(0, BigDecimal.valueOf(4.1).compareTo(savedTask.getMape()));
        assertTrue(savedTask.getPredictedSeries().contains("1260"));
        assertFalse(savedTask.getPredictedSeries().contains("1420"));

        ArgumentCaptor<CongestionAlert> alertCaptor = ArgumentCaptor.forClass(CongestionAlert.class);
        verify(f.alertMapper, times(1)).insert(alertCaptor.capture());
        assertTrue(alertCaptor.getValue().getMessage().contains("MLP_NN"));
        assertTrue(alertCaptor.getValue().getMessage().contains("三模型对比预测"));
        assertTrue(alertCaptor.getValue().getMessage().contains("1260"));
    }

    @Test
    void compare_persistsMlpNnFallbackWhenOfflineFallback() {
        PythonPredictClient.ModelOutput heuristic = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1180), Map.of("time", "10:30", "flow", 1140)),
                48.5, 60.2, 5.8);
        PythonPredictClient.ModelOutput ewma = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1120), Map.of("time", "10:30", "flow", 1100)),
                64.0, 79.0, 8.1);
        CompareTestFixture f = new CompareTestFixture(1200,
                new PythonPredictClient.CompareModelsResult(heuristic, "MLP_NN_FALLBACK", heuristic, ewma, false, true, 9),
                null);

        ApiResponse<ComparePredictVO> resp = f.controller.compare(
                ComparePredictRequest.from(1L, 2, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(1, f.predictClient.compareModelsCalls);
        ComparePredictVO data = resp.getData();
        assertEquals("MLP_NN_FALLBACK", data.modelName());
        assertEquals("MLP_NN_FALLBACK", data.stGruModelUsed());
        assertFalse(data.dlModelReady());
        assertTrue(data.fallback());
        assertEquals(1180, data.peakFlow());
        assertEquals("10:15", data.peakTime());
        assertFalse(data.alertTriggered());
        assertNull(data.alertId());

        assertEquals(data.mlpNn().predictedSeries(), data.stGru().predictedSeries());
        assertEquals(data.mlpNn().metrics(), data.stGru().metrics());

        ArgumentCaptor<PredictionTask> taskCaptor = ArgumentCaptor.forClass(PredictionTask.class);
        verify(f.taskMapper, times(1)).insert(taskCaptor.capture());
        PredictionTask savedTask = taskCaptor.getValue();
        assertEquals("MLP_NN_FALLBACK", savedTask.getModelName());
        assertEquals(0, BigDecimal.valueOf(48.5).compareTo(savedTask.getMae()));
        assertEquals(0, BigDecimal.valueOf(60.2).compareTo(savedTask.getRmse()));
        assertEquals(0, BigDecimal.valueOf(5.8).compareTo(savedTask.getMape()));

        verify(f.alertMapper, never()).insert(any(CongestionAlert.class));
        assertEquals(0, f.alertEventBus.publishedCount);
    }

    @Test
    void run_returnsStronglyTypedVoWithCompatibleJsonContract() {
        PythonPredictClient.PredictResult runStub = new PythonPredictClient.PredictResult(
                "MLP_NN",
                List.of(Map.of("time", "10:15", "flow", 1250), Map.of("time", "10:30", "flow", 1310)),
                28.0, 36.5, 3.4, false);
        CompareTestFixture f = new CompareTestFixture(1200, null, runStub);

        ApiResponse<RunPredictVO> resp = f.controller.run(
                RunPredictRequest.from(1L, "MLP_NN", 2, true), f.auth);

        assertEquals(200, resp.getCode());
        RunPredictVO data = resp.getData();
        assertNotNull(data);
        assertEquals(101L, data.taskId());
        assertEquals("MLP_NN", data.modelName());
        assertEquals(1310, data.peakFlow());
        assertEquals("10:30", data.peakTime());
        assertTrue(data.alertTriggered());
        assertEquals(202L, data.alertId());
        assertFalse(data.duplicateDetected());

        JsonNode json = objectMapper.valueToTree(data);
        for (String field : List.of(
                "taskId", "stationId", "stationName", "modelName", "fallback", "threshold",
                "recentHistory", "predictedSeries", "peakFlow", "peakTime", "metrics",
                "alertTriggered", "alertId", "duplicateDetected", "existingAlertId", "existingAlertTime")) {
            assertTrue(json.has(field), "RunPredictVO JSON must contain field: " + field);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void history_usesNoCountPaginationOf20() {
        CompareTestFixture f = new CompareTestFixture(1200, null, null);
        PredictionTask t = new PredictionTask();
        t.setId(55L);
        t.setStationId(1L);
        when(f.taskMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            Page<PredictionTask> p = inv.getArgument(0);
            p.setRecords(List.of(t));
            return p;
        });

        ApiResponse<List<PredictionTask>> resp = f.controller.history(1L);

        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        assertEquals(55L, resp.getData().get(0).getId());

        ArgumentCaptor<Page<PredictionTask>> pageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(f.taskMapper).selectPage(pageCaptor.capture(), any());
        assertEquals(1L, pageCaptor.getValue().getCurrent());
        assertEquals(20L, pageCaptor.getValue().getSize());
        assertFalse(pageCaptor.getValue().searchCount(), "Top-N query must disable COUNT(*)");
    }

    @Test
    @SuppressWarnings("unchecked")
    void transactionBoundary_keepsHttpCacheEvictionAndEventPublishOutsideTransaction() {
        PythonPredictClient.ModelOutput stGru = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1360)), 20.0, 28.0, 2.5);
        PythonPredictClient.ModelOutput mlp = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1210)), 32.0, 42.0, 4.0);
        PythonPredictClient.ModelOutput ewma = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1100)), 50.0, 66.0, 7.0);

        List<String> events = new ArrayList<>();
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                events.add("TX_BEGIN");
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                events.add("TX_COMMIT");
            }

            @Override
            public void rollback(TransactionStatus status) {
                events.add("TX_ROLLBACK");
            }
        };

        StubPythonPredictClient recordingClient = new StubPythonPredictClient(
                new PythonPredictClient.CompareModelsResult(stGru, "ST_GRU", mlp, ewma, true, false, 15),
                null,
                events);
        NoopCacheAndLockService recordingCache = new NoopCacheAndLockService(events);
        RecordingAlertEventBus recordingEventBus = new RecordingAlertEventBus(recordingCache, events);

        CompareTestFixture f = new CompareTestFixture(1200, recordingClient, recordingCache, recordingEventBus, txManager);
        doAnswer(inv -> {
            events.add("TASK_INSERT");
            PredictionTask t = inv.getArgument(0);
            t.setId(101L);
            return 1;
        }).when(f.taskMapper).insert(any(PredictionTask.class));
        when(f.alertMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            events.add("ALERT_DEDUP_CHECK");
            Page<CongestionAlert> p = inv.getArgument(0);
            p.setRecords(List.of());
            return p;
        });
        doAnswer(inv -> {
            events.add("ALERT_INSERT");
            CongestionAlert a = inv.getArgument(0);
            a.setId(202L);
            return 1;
        }).when(f.alertMapper).insert(any(CongestionAlert.class));

        ApiResponse<ComparePredictVO> resp = f.controller.compare(
                ComparePredictRequest.from(1L, 1, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(202L, resp.getData().alertId());

        // 验证严格调用顺序：Python HTTP（事务外） -> 开启事务 -> task insert + alert 查重 + alert insert -> 提交事务 -> 驱逐缓存 + 推送事件（事务外）
        assertEquals(List.of(
                "PYTHON_HTTP",
                "TX_BEGIN",
                "TASK_INSERT",
                "ALERT_DEDUP_CHECK",
                "ALERT_INSERT",
                "TX_COMMIT",
                "CACHE_EVICT:" + DashboardController.CACHE_KEY_SUMMARY,
                "EVENT_PUBLISH:202"
        ), events);
    }

    @Test
    @SuppressWarnings("unchecked")
    void compare_detectsDuplicatePendingAlertAndSkipsInsertAndNotify() {
        PythonPredictClient.ModelOutput stGru = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1360)), 20.0, 28.0, 2.5);
        CompareTestFixture f = new CompareTestFixture(1200,
                new PythonPredictClient.CompareModelsResult(stGru, "ST_GRU", stGru, stGru, true, false, 15),
                null);
        CongestionAlert existing = new CongestionAlert();
        existing.setId(909L);
        existing.setCreatedAt(LocalDateTime.of(2026, 12, 22, 9, 45, 0));
        when(f.alertMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            Page<CongestionAlert> p = inv.getArgument(0);
            p.setRecords(List.of(existing));
            return p;
        });

        ApiResponse<ComparePredictVO> resp = f.controller.compare(
                ComparePredictRequest.from(1L, 1, true), f.auth);

        assertEquals(200, resp.getCode());
        ComparePredictVO data = resp.getData();
        assertTrue(data.alertTriggered());
        assertNull(data.alertId());
        assertTrue(data.duplicateDetected());
        assertEquals(909L, data.existingAlertId());
        assertTrue(data.existingAlertTime().contains("2026-12-22"));
        verify(f.alertMapper, never()).insert(any(CongestionAlert.class));
        assertEquals(0, f.alertEventBus.publishedCount);
    }

    static class StubPythonPredictClient extends PythonPredictClient {
        private final CompareModelsResult compareStub;
        private final PredictResult runStub;
        private final List<String> events;
        int compareModelsCalls = 0;

        StubPythonPredictClient(CompareModelsResult compareStub, PredictResult runStub) {
            this(compareStub, runStub, null);
        }

        StubPythonPredictClient(CompareModelsResult compareStub, PredictResult runStub, List<String> events) {
            super("http://127.0.0.1:19999", 500, new ObjectMapper());
            this.compareStub = compareStub;
            this.runStub = runStub;
            this.events = events;
        }

        @Override
        public PredictResult predict(Long stationId, String modelName, int horizonSteps, List<Map<String, Object>> history) {
            if (events != null) events.add("PYTHON_HTTP");
            return runStub;
        }

        @Override
        public CompareModelsResult predictCompareModels(Long stationId,
                                                        int horizonSteps,
                                                        List<Map<String, Object>> history,
                                                        List<Double> neighborFlows) {
            compareModelsCalls++;
            if (events != null) events.add("PYTHON_HTTP");
            return compareStub;
        }
    }

    static class NoopCacheAndLockService extends CacheAndLockService {
        private final List<String> events;

        NoopCacheAndLockService() {
            this(null);
        }

        NoopCacheAndLockService(List<String> events) {
            super(null, false);
            this.events = events;
        }

        @Override
        public void evictCache(String... keys) {
            if (events != null && keys != null) {
                for (String key : keys) {
                    events.add("CACHE_EVICT:" + key);
                }
            }
        }
    }

    static class RecordingAlertEventBus extends AlertEventBus {
        private final List<String> events;
        int publishedCount = 0;

        RecordingAlertEventBus(CacheAndLockService cacheAndLockService) {
            this(cacheAndLockService, null);
        }

        RecordingAlertEventBus(CacheAndLockService cacheAndLockService, List<String> events) {
            super(cacheAndLockService, null);
            this.events = events;
        }

        @Override
        public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
            publishedCount++;
            if (events != null) events.add("EVENT_PUBLISH:" + alertId);
        }
    }

    private static final class CompareTestFixture {
        final RoadStationMapper stationMapper = mock(RoadStationMapper.class);
        final TrafficRecordMapper recordMapper = mock(TrafficRecordMapper.class);
        final PredictionTaskMapper taskMapper = mock(PredictionTaskMapper.class);
        final CongestionAlertMapper alertMapper = mock(CongestionAlertMapper.class);
        final StubPythonPredictClient predictClient;
        final CacheAndLockService cacheAndLockService;
        final RecordingAlertEventBus alertEventBus;
        final PredictionService service;
        final PredictionController controller;
        final Authentication auth;

        CompareTestFixture(int flowThreshold,
                           PythonPredictClient.CompareModelsResult compareStub,
                           PythonPredictClient.PredictResult runStub) {
            this(flowThreshold,
                    new StubPythonPredictClient(compareStub, runStub),
                    new NoopCacheAndLockService(),
                    null,
                    null);
        }

        @SuppressWarnings("unchecked")
        CompareTestFixture(int flowThreshold,
                           PythonPredictClient predictClient,
                           CacheAndLockService cacheAndLockService,
                           RecordingAlertEventBus alertEventBus,
                           PlatformTransactionManager txManager) {
            this.predictClient = predictClient instanceof StubPythonPredictClient stub ? stub : null;
            this.cacheAndLockService = cacheAndLockService;
            this.alertEventBus = alertEventBus != null ? alertEventBus : new RecordingAlertEventBus(cacheAndLockService);

            RoadStation station = new RoadStation();
            station.setId(1L);
            station.setStationName("经十路主干道卡口");
            station.setDistrict("历下区");
            station.setFlowThreshold(flowThreshold);
            station.setStatus(1);

            List<TrafficRecord> descRows = new ArrayList<>();
            LocalDateTime base = LocalDateTime.of(2026, 12, 22, 10, 0, 0);
            for (int i = 0; i < 6; i++) {
                TrafficRecord r = new TrafficRecord();
                r.setStationId(1L);
                r.setRecordTime(base.minusMinutes(i * 15L));
                r.setFlowCount(1050 - i * 20);
                r.setAvgSpeed(new BigDecimal("35.0"));
                r.setOccupancy(new BigDecimal("42.0"));
                descRows.add(r);
            }

            when(stationMapper.selectById(1L)).thenReturn(station);
            when(stationMapper.selectList(any())).thenReturn(List.of());
            when(recordMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
                Page<TrafficRecord> page = inv.getArgument(0);
                page.setRecords(new ArrayList<>(descRows));
                return page;
            });
            when(alertMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
                Page<CongestionAlert> page = inv.getArgument(0);
                page.setRecords(List.of());
                return page;
            });
            doAnswer(inv -> {
                PredictionTask t = inv.getArgument(0);
                t.setId(101L);
                return 1;
            }).when(taskMapper).insert(any(PredictionTask.class));
            doAnswer(inv -> {
                CongestionAlert a = inv.getArgument(0);
                a.setId(202L);
                return 1;
            }).when(alertMapper).insert(any(CongestionAlert.class));

            this.service = new PredictionService(
                    stationMapper, recordMapper, taskMapper, alertMapper,
                    predictClient, new ObjectMapper(), this.cacheAndLockService, this.alertEventBus, txManager);
            this.controller = new PredictionController(this.service);
            this.auth = new UsernamePasswordAuthenticationToken(
                    new JwtAuthFilter.LoginUser(7L, "dispatcher", "DISPATCHER"), null, List.of());
        }
    }
}
