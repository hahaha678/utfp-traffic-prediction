package com.utfp.traffic.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.service.DashboardService;
import com.utfp.traffic.vo.dashboard.DashboardSummaryVO;
import com.utfp.traffic.vo.dashboard.DistrictRankingVO;
import com.utfp.traffic.vo.dashboard.MapStationVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DashboardDistrictRankingTest {

    @Mock
    private RoadStationMapper stationMapper;
    @Mock
    private TrafficRecordMapper recordMapper;
    @Mock
    private CongestionAlertMapper alertMapper;

    private ObjectMapper objectMapper;
    private CacheAndLockService cacheAndLockService;
    private DashboardService dashboardService;
    private DashboardController controller;

    @BeforeEach
    void setUp() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        objectMapper = new ObjectMapper();
        cacheAndLockService = new CacheAndLockService(emptyProvider, false);
        dashboardService = new DashboardService(
                stationMapper, recordMapper, alertMapper, cacheAndLockService, objectMapper);
        controller = new DashboardController(dashboardService);
    }

    @Test
    void cacheKeyConstantsRemainCompatibleBetweenControllerAndService() {
        assertEquals(DashboardService.CACHE_KEY_SUMMARY, DashboardController.CACHE_KEY_SUMMARY);
        assertEquals(DashboardService.CACHE_KEY_MAP_STATIONS, DashboardController.CACHE_KEY_MAP_STATIONS);
        assertEquals(DashboardService.CACHE_KEY_DISTRICT_RANKING, DashboardController.CACHE_KEY_DISTRICT_RANKING);
    }

    @Test
    void districtRankingComputesMetricsAndSortsByLoadRatioDescWithoutNPlusOne() {
        RoadStation s1 = station(1L, "历下区", 1000);
        RoadStation s2 = station(2L, "历下区", 1000);
        RoadStation s3 = station(3L, "市中区", 1000);
        when(stationMapper.selectList(any())).thenReturn(List.of(s1, s2, s3));

        TrafficRecord r1 = record(1L, 1200, "20.0", 2);
        TrafficRecord r2 = record(2L, 800, "30.0", 1);
        TrafficRecord r3 = record(3L, 1100, "22.5", 2);
        when(recordMapper.selectLatestForEnabledStations()).thenReturn(List.of(r1, r2, r3));

        ApiResponse<List<DistrictRankingVO>> resp = controller.districtRanking();
        assertEquals(200, resp.getCode());
        List<DistrictRankingVO> list = resp.getData();
        assertEquals(2, list.size());

        // 市中区: loadRatio = 110.0, severity = 100.0 => congestionIndex = 110*0.7 + 100*0.3 = 107.0
        DistrictRankingVO first = list.get(0);
        assertEquals("市中区", first.district());
        assertEquals(1, first.stationCount());
        assertEquals(1, first.congestedCount());
        assertEquals(0, first.slowCount());
        assertEquals(1100, first.avgFlow());
        assertEquals(22.5, first.avgSpeed());
        assertEquals(110.0, first.loadRatio());
        assertEquals(107.0, first.congestionIndex());

        // 历下区: loadRatio = (120 + 80)/2 = 100.0, severity = (100+50)/2 = 75.0 => congestionIndex = 70 + 22.5 = 92.5
        DistrictRankingVO second = list.get(1);
        assertEquals("历下区", second.district());
        assertEquals(2, second.stationCount());
        assertEquals(1, second.congestedCount());
        assertEquals(1, second.slowCount());
        assertEquals(1000, second.avgFlow());
        assertEquals(25.0, second.avgSpeed());
        assertEquals(100.0, second.loadRatio());
        assertEquals(92.5, second.congestionIndex());

        assertNotNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_DISTRICT_RANKING));
        verify(recordMapper, times(1)).selectLatestForEnabledStations();
        verify(recordMapper, never()).selectOne(any());
    }

    @Test
    void districtRankingUsesCacheWhenPresent() {
        String cachedJson = "[{\"district\":\"历城区\",\"stationCount\":2,\"congestedCount\":1,\"slowCount\":0,\"avgFlow\":950,\"avgSpeed\":28.4,\"loadRatio\":95.0,\"congestionIndex\":81.5}]";
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_DISTRICT_RANKING, cachedJson, Duration.ofSeconds(30));

        ApiResponse<List<DistrictRankingVO>> resp = controller.districtRanking();
        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        assertEquals("历城区", resp.getData().get(0).district());
        assertEquals(95.0, resp.getData().get(0).loadRatio());
        verifyNoInteractions(stationMapper, recordMapper);
    }

    @Test
    void summaryUsesBatchQueriesAndPerStationRounding() throws Exception {
        RoadStation s1 = station(1L, "历下区", 1200);
        RoadStation s2 = station(2L, "市中区", 1200);
        when(stationMapper.selectList(any())).thenReturn(List.of(s1, s2));

        TrafficRecord r1 = record(1L, 1300, "21.0", 2);
        r1.setRecordTime(LocalDateTime.of(2026, 12, 21, 12, 0, 0));
        TrafficRecord r2 = record(2L, 900, "31.0", 1);
        r2.setRecordTime(LocalDateTime.of(2026, 12, 21, 12, 0, 0));
        when(recordMapper.selectLatestForEnabledStations()).thenReturn(List.of(r1, r2));

        // 10 / 4.0 = 2.5 -> Math.round = 3; 10 / 4.0 = 2.5 -> Math.round = 3 => per-station sum = 6 (vs global round(20/4)=5)
        when(recordMapper.select24hFlowSumForEnabledStations()).thenReturn(List.of(
                Map.of("stationId", 1L, "sumFlow", BigDecimal.valueOf(10)),
                Map.of("stationId", 2L, "sumFlow", BigDecimal.valueOf(10))
        ));
        when(alertMapper.selectCount(any())).thenReturn(3L);

        ApiResponse<DashboardSummaryVO> resp = controller.summary();
        assertEquals(200, resp.getCode());
        DashboardSummaryVO data = resp.getData();
        assertEquals(6L, data.totalFlow());
        assertEquals(26.0, data.avgSpeed());
        assertEquals(2, data.totalStations());
        assertEquals(1, data.congestedStations());
        assertEquals(1, data.slowStations());
        assertEquals(3L, data.pendingAlerts());
        assertEquals("CAFFEINE_FALLBACK", data.cacheMode());

        // 验证第二次调用走缓存 JSON 反序列化，不再访问 DB
        ApiResponse<DashboardSummaryVO> cachedResp = controller.summary();
        assertEquals(data, cachedResp.getData());

        // 验证 JSON 契约字段与既有接口 100% 兼容
        JsonNode json = objectMapper.valueToTree(data);
        assertEquals(6L, json.get("totalFlow").asLong());
        assertEquals(26.0, json.get("avgSpeed").asDouble());
        assertEquals(2, json.get("totalStations").asInt());
        assertEquals(1, json.get("congestedStations").asInt());
        assertEquals(1, json.get("slowStations").asInt());
        assertEquals(3L, json.get("pendingAlerts").asLong());
        assertEquals("CAFFEINE_FALLBACK", json.get("cacheMode").asText());

        verify(recordMapper, times(1)).selectLatestForEnabledStations();
        verify(recordMapper, times(1)).select24hFlowSumForEnabledStations();
        verify(recordMapper, never()).selectOne(any());
        verify(recordMapper, never()).sumFlowSince(any(), any());
    }

    @Test
    void mapStationsUsesSingleBatchQueryWithoutNPlusOne() {
        RoadStation s1 = station(1L, "历下区", 1200);
        s1.setStationCode("JN-001");
        s1.setStationName("经十路历山路口");
        when(stationMapper.selectList(any())).thenReturn(List.of(s1));

        TrafficRecord r1 = record(1L, 1280, "19.5", 2);
        r1.setRecordTime(LocalDateTime.of(2026, 12, 21, 18, 0, 0));
        when(recordMapper.selectLatestForEnabledStations()).thenReturn(List.of(r1));

        ApiResponse<List<MapStationVO>> resp = controller.mapStations();
        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        MapStationVO vo = resp.getData().get(0);
        assertEquals("JN-001", vo.stationCode());
        assertEquals(1280, vo.flowCount());
        assertEquals(2, vo.congestionLevel());
        assertEquals("2026-12-21T18:00", vo.recordTime());

        // 验证第二次调用走缓存 JSON 反序列化
        ApiResponse<List<MapStationVO>> cachedResp = controller.mapStations();
        assertEquals(resp.getData(), cachedResp.getData());

        verify(recordMapper, times(1)).selectLatestForEnabledStations();
        verify(recordMapper, never()).selectOne(any());
    }

    private RoadStation station(Long id, String district, int flowThreshold) {
        RoadStation s = new RoadStation();
        s.setId(id);
        s.setDistrict(district);
        s.setFlowThreshold(flowThreshold);
        s.setStatus(1);
        return s;
    }

    private TrafficRecord record(Long stationId, int flow, String speed, int level) {
        TrafficRecord r = new TrafficRecord();
        r.setStationId(stationId);
        r.setFlowCount(flow);
        r.setAvgSpeed(new BigDecimal(speed));
        r.setCongestionLevel(level);
        return r;
    }
}
