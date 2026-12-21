package com.utfp.traffic.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.Duration;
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

    private CacheAndLockService cacheAndLockService;
    private DashboardController controller;

    @BeforeEach
    void setUp() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        cacheAndLockService = new CacheAndLockService(emptyProvider, false);
        controller = new DashboardController(
                stationMapper, recordMapper, alertMapper, cacheAndLockService, new ObjectMapper());
    }

    @Test
    void districtRankingComputesMetricsAndSortsByLoadRatioDesc() {
        RoadStation s1 = station(1L, "历下区", 1000);
        RoadStation s2 = station(2L, "历下区", 1000);
        RoadStation s3 = station(3L, "市中区", 1000);
        when(stationMapper.selectList(any())).thenReturn(List.of(s1, s2, s3));

        TrafficRecord r1 = record(1L, 1200, "20.0", 2);
        TrafficRecord r2 = record(2L, 800, "30.0", 1);
        TrafficRecord r3 = record(3L, 1100, "22.5", 2);
        when(recordMapper.selectOne(any())).thenReturn(r1, r2, r3);

        ApiResponse<List<Map<String, Object>>> resp = controller.districtRanking();
        assertEquals(200, resp.getCode());
        List<Map<String, Object>> list = resp.getData();
        assertEquals(2, list.size());

        // 市中区: loadRatio = 110.0, severity = 100.0 => congestionIndex = 110*0.7 + 100*0.3 = 107.0
        Map<String, Object> first = list.get(0);
        assertEquals("市中区", first.get("district"));
        assertEquals(1, first.get("stationCount"));
        assertEquals(1, first.get("congestedCount"));
        assertEquals(0, first.get("slowCount"));
        assertEquals(1100, first.get("avgFlow"));
        assertEquals(22.5, first.get("avgSpeed"));
        assertEquals(110.0, first.get("loadRatio"));
        assertEquals(107.0, first.get("congestionIndex"));

        // 历下区: loadRatio = (120 + 80)/2 = 100.0, severity = (100+50)/2 = 75.0 => congestionIndex = 70 + 22.5 = 92.5
        Map<String, Object> second = list.get(1);
        assertEquals("历下区", second.get("district"));
        assertEquals(2, second.get("stationCount"));
        assertEquals(1, second.get("congestedCount"));
        assertEquals(1, second.get("slowCount"));
        assertEquals(1000, second.get("avgFlow"));
        assertEquals(25.0, second.get("avgSpeed"));
        assertEquals(100.0, second.get("loadRatio"));
        assertEquals(92.5, second.get("congestionIndex"));

        assertNotNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_DISTRICT_RANKING));
    }

    @Test
    void districtRankingUsesCacheWhenPresent() {
        String cachedJson = "[{\"district\":\"历城区\",\"stationCount\":2,\"congestedCount\":1,\"slowCount\":0,\"avgFlow\":950,\"avgSpeed\":28.4,\"loadRatio\":95.0,\"congestionIndex\":81.5}]";
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_DISTRICT_RANKING, cachedJson, Duration.ofSeconds(30));

        ApiResponse<List<Map<String, Object>>> resp = controller.districtRanking();
        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        assertEquals("历城区", resp.getData().get(0).get("district"));
        verifyNoInteractions(stationMapper, recordMapper);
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
