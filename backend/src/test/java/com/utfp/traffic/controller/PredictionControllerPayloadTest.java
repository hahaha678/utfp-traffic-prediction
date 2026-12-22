package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.client.PythonPredictClient;
import com.utfp.traffic.common.ApiResponse;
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
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PredictionControllerPayloadTest {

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

        List<Map<String, Object>> payload = PredictionController.buildHistoryPayload(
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
    @SuppressWarnings("unchecked")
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
                new PythonPredictClient.CompareModelsResult(stGru, "ST_GRU", mlp, ewma, true, false, 24));

        ApiResponse<Map<String, Object>> resp = f.controller.compare(
                new PredictionController.ComparePredictReq(1L, 2, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(1, f.predictClient.compareModelsCalls);
        Map<String, Object> data = resp.getData();
        assertEquals("ST_GRU", data.get("modelName"));
        assertEquals("ST_GRU", data.get("stGruModelUsed"));
        assertEquals(true, data.get("dlModelReady"));
        assertEquals(false, data.get("fallback"));
        assertEquals(1380, data.get("peakFlow"));
        assertEquals("10:30", data.get("peakTime"));
        assertEquals(true, data.get("alertTriggered"));
        assertEquals(202L, data.get("alertId"));

        Map<String, Object> stGruResp = (Map<String, Object>) data.get("stGru");
        assertNotNull(stGruResp);
        assertEquals(2, ((List<?>) stGruResp.get("predictedSeries")).size());
        assertNotNull(data.get("mlpNn"));
        assertNotNull(data.get("ewma"));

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
    void compare_persistsMlpNnAndUsesMlpPeakWhenStGruInternallyFallsBack() throws Exception {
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
                new PythonPredictClient.CompareModelsResult(stGruFallback, "MLP_NN", mlp, ewma, false, false, 16));

        ApiResponse<Map<String, Object>> resp = f.controller.compare(
                new PredictionController.ComparePredictReq(1L, 2, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(1, f.predictClient.compareModelsCalls);
        Map<String, Object> data = resp.getData();
        assertEquals("MLP_NN", data.get("modelName"));
        assertEquals("MLP_NN", data.get("stGruModelUsed"));
        assertEquals(false, data.get("dlModelReady"));
        assertEquals(false, data.get("fallback"));
        assertEquals(1260, data.get("peakFlow"));
        assertEquals("10:15", data.get("peakTime"));
        assertEquals(true, data.get("alertTriggered"));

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
    @SuppressWarnings("unchecked")
    void compare_persistsMlpNnFallbackWhenOfflineFallback() throws Exception {
        PythonPredictClient.ModelOutput heuristic = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1180), Map.of("time", "10:30", "flow", 1140)),
                48.5, 60.2, 5.8);
        PythonPredictClient.ModelOutput ewma = new PythonPredictClient.ModelOutput(
                List.of(Map.of("time", "10:15", "flow", 1120), Map.of("time", "10:30", "flow", 1100)),
                64.0, 79.0, 8.1);
        CompareTestFixture f = new CompareTestFixture(1200,
                new PythonPredictClient.CompareModelsResult(heuristic, "MLP_NN_FALLBACK", heuristic, ewma, false, true, 9));

        ApiResponse<Map<String, Object>> resp = f.controller.compare(
                new PredictionController.ComparePredictReq(1L, 2, true), f.auth);

        assertEquals(200, resp.getCode());
        assertEquals(1, f.predictClient.compareModelsCalls);
        Map<String, Object> data = resp.getData();
        assertEquals("MLP_NN_FALLBACK", data.get("modelName"));
        assertEquals("MLP_NN_FALLBACK", data.get("stGruModelUsed"));
        assertEquals(false, data.get("dlModelReady"));
        assertEquals(true, data.get("fallback"));
        assertEquals(1180, data.get("peakFlow"));
        assertEquals("10:15", data.get("peakTime"));
        assertEquals(false, data.get("alertTriggered"));
        assertNull(data.get("alertId"));

        Map<String, Object> stGruResp = (Map<String, Object>) data.get("stGru");
        Map<String, Object> mlpResp = (Map<String, Object>) data.get("mlpNn");
        assertEquals(mlpResp.get("predictedSeries"), stGruResp.get("predictedSeries"));
        assertEquals(mlpResp.get("metrics"), stGruResp.get("metrics"));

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

    private static final class StubPythonPredictClient extends PythonPredictClient {
        private final CompareModelsResult stubResult;
        int compareModelsCalls = 0;

        StubPythonPredictClient(CompareModelsResult stubResult) {
            super("http://127.0.0.1:19999", 500, new ObjectMapper());
            this.stubResult = stubResult;
        }

        @Override
        public CompareModelsResult predictCompareModels(Long stationId,
                                                        int horizonSteps,
                                                        List<Map<String, Object>> history,
                                                        List<Double> neighborFlows) {
            compareModelsCalls++;
            return stubResult;
        }
    }

    private static final class NoopCacheAndLockService extends CacheAndLockService {
        NoopCacheAndLockService() {
            super(null, false);
        }
    }

    private static final class RecordingAlertEventBus extends AlertEventBus {
        int publishedCount = 0;

        RecordingAlertEventBus(CacheAndLockService cacheAndLockService) {
            super(cacheAndLockService, null);
        }

        @Override
        public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
            publishedCount++;
        }
    }

    private static final class CompareTestFixture {
        final RoadStationMapper stationMapper = mock(RoadStationMapper.class);
        final TrafficRecordMapper recordMapper = mock(TrafficRecordMapper.class);
        final PredictionTaskMapper taskMapper = mock(PredictionTaskMapper.class);
        final CongestionAlertMapper alertMapper = mock(CongestionAlertMapper.class);
        final StubPythonPredictClient predictClient;
        final NoopCacheAndLockService cacheAndLockService = new NoopCacheAndLockService();
        final RecordingAlertEventBus alertEventBus = new RecordingAlertEventBus(cacheAndLockService);
        final PredictionController controller;
        final Authentication auth;

        CompareTestFixture(int flowThreshold, PythonPredictClient.CompareModelsResult stubResult) {
            this.predictClient = new StubPythonPredictClient(stubResult);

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
            when(recordMapper.selectList(any())).thenReturn(descRows);
            when(alertMapper.selectOne(any())).thenReturn(null);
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

            this.controller = new PredictionController(
                    stationMapper, recordMapper, taskMapper, alertMapper,
                    predictClient, new ObjectMapper(), cacheAndLockService, alertEventBus);
            this.auth = new UsernamePasswordAuthenticationToken(
                    new JwtAuthFilter.LoginUser(7L, "dispatcher", "DISPATCHER"), null, List.of());
        }
    }
}
