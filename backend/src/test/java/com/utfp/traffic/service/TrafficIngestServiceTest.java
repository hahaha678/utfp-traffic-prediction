package com.utfp.traffic.service;

import com.utfp.traffic.common.TooManyRequestsException;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TrafficIngestServiceTest {

    @Mock
    private TrafficRecordMapper trafficRecordMapper;
    @Mock
    private RoadStationMapper roadStationMapper;

    private CacheAndLockService cacheAndLockService;
    private RoadStation station1;
    private RoadStation station2;

    @BeforeEach
    void setUp() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        cacheAndLockService = new CacheAndLockService(emptyProvider, false);

        station1 = new RoadStation();
        station1.setId(1L);
        station1.setStationCode("JN-001");
        station1.setStationName("经十路历山路口");
        station1.setFlowThreshold(1200);
        station1.setSpeedThreshold(BigDecimal.valueOf(25.0));

        station2 = new RoadStation();
        station2.setId(2L);
        station2.setStationCode("JN-002");
        station2.setStationName("泉城路天地坛街");
        station2.setFlowThreshold(1000);
        station2.setSpeedThreshold(BigDecimal.valueOf(25.0));
    }

    @Test
    void semaphoreWholeBatchAdmissionRejects429WithZeroPartialEnqueue() {
        when(roadStationMapper.selectList(null)).thenReturn(List.of(station1));
        when(trafficRecordMapper.upsertBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());

        TrafficIngestService service = new TrafficIngestService(
                trafficRecordMapper, roadStationMapper, cacheAndLockService,
                Runnable::run, 5, 200, 500L, false);

        // 先入队 3 条，剩余 2 个许可
        TrafficIngestService.IngestResult first = service.ingestBatch(List.of(
                item("JN-001", "2026-12-21 10:00:00", 500, "40.0"),
                item("JN-001", "2026-12-21 10:01:00", 520, "39.0"),
                item("JN-001", "2026-12-21 10:02:00", 540, "38.0")
        ), false);
        assertEquals(3, first.accepted());
        assertEquals(3, first.queueSize());
        assertEquals(2, service.getStats().get("availablePermits"));

        // 再提交 3 条 > 剩余 2 个许可，必须整批 429 拒绝且零部分入队
        List<TrafficIngestService.IngestRecordItem> overflowBatch = List.of(
                item("JN-001", "2026-12-21 10:03:00", 560, "37.0"),
                item("JN-001", "2026-12-21 10:04:00", 580, "36.0"),
                item("JN-001", "2026-12-21 10:05:00", 600, "35.0")
        );
        TooManyRequestsException ex = assertThrows(
                TooManyRequestsException.class,
                () -> service.ingestBatch(overflowBatch, false));
        assertTrue(ex.getRetryAfterSeconds() >= 1L);

        Map<String, Object> statsAfterReject = service.getStats();
        assertEquals(3, statsAfterReject.get("queueSize"));
        assertEquals(2, statsAfterReject.get("availablePermits"));
        assertEquals(3L, statsAfterReject.get("rejectedCount"));
        assertEquals(3L, statsAfterReject.get("acceptedCount"));

        // 提交恰好 2 条可以成功入队，随后刷盘应完整释放全部 5 个许可
        TrafficIngestService.IngestResult exactFit = service.ingestBatch(List.of(
                item("JN-001", "2026-12-21 10:03:00", 560, "37.0"),
                item("JN-001", "2026-12-21 10:04:00", 580, "36.0")
        ), false);
        assertEquals(2, exactFit.accepted());
        assertEquals(5, exactFit.queueSize());
        assertEquals(0, service.getStats().get("availablePermits"));

        int flushed = service.drainAndFlush();
        assertEquals(5, flushed);
        assertEquals(0, service.getStats().get("queueSize"));
        assertEquals(5, service.getStats().get("availablePermits"));
        assertEquals(5L, service.getStats().get("flushedCount"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void drainAndFlushDeduplicatesKeepingLatestSortsAscendingAndEvictsDashboardCache() {
        when(roadStationMapper.selectList(null)).thenReturn(List.of(station1, station2));
        when(trafficRecordMapper.upsertBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());

        cacheAndLockService.putCache(DashboardController.CACHE_KEY_SUMMARY, "{\"totalFlow\":1}", Duration.ofSeconds(30));
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_MAP_STATIONS, "[]", Duration.ofSeconds(30));
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_DISTRICT_RANKING, "[]", Duration.ofSeconds(30));

        TrafficIngestService service = new TrafficIngestService(
                trafficRecordMapper, roadStationMapper, cacheAndLockService,
                Runnable::run, 100, 200, 500L, false);

        // 乱序 + 同一 (stationId, recordTime) 重复两次（后者 flowCount=1350 应覆盖前者 700）
        service.ingestBatch(List.of(
                item("JN-002", "2026-12-21 12:15:00", 900, "30.0"),
                item("JN-001", "2026-12-21 12:15:00", 700, "35.0"),
                item("JN-001", "2026-12-21 12:00:00", 600, "40.0"),
                item("JN-001", "2026-12-21 12:15:00", 1350, "18.5"),
                item("JN-002", "2026-12-21 12:00:00", 850, "32.0")
        ), true);

        ArgumentCaptor<List<TrafficRecord>> captor = ArgumentCaptor.forClass(List.class);
        verify(trafficRecordMapper, times(1)).upsertBatch(captor.capture());
        List<TrafficRecord> written = captor.getValue();
        assertEquals(4, written.size());

        // 严格按 (stationId ASC, recordTime ASC) 排序
        assertEquals(1L, written.get(0).getStationId());
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 0, 0), written.get(0).getRecordTime());
        assertEquals(600, written.get(0).getFlowCount());

        assertEquals(1L, written.get(1).getStationId());
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 15, 0), written.get(1).getRecordTime());
        assertEquals(1350, written.get(1).getFlowCount());
        assertEquals(2, written.get(1).getCongestionLevel());

        assertEquals(2L, written.get(2).getStationId());
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 0, 0), written.get(2).getRecordTime());

        assertEquals(2L, written.get(3).getStationId());
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 15, 0), written.get(3).getRecordTime());

        // 刷盘后驱逐大屏缓存，且统计去重与落库数准确
        assertNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_SUMMARY));
        assertNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_MAP_STATIONS));
        assertNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_DISTRICT_RANKING));
        assertEquals(1L, service.getStats().get("deduplicatedCount"));
        assertEquals(4L, service.getStats().get("flushedCount"));
        assertEquals(4L, service.getStats().get("persistedCount"));
    }

    @Test
    void batchUpsertFailureFallsBackPerRecordAndTracksFailedCount() {
        when(roadStationMapper.selectList(null)).thenReturn(List.of(station1));

        List<Integer> persistedFlows = new ArrayList<>();
        when(trafficRecordMapper.upsertBatch(anyList())).thenAnswer(inv -> {
            List<TrafficRecord> batch = inv.getArgument(0);
            if (batch.size() > 1) {
                throw new RuntimeException("simulated batch deadlock");
            }
            TrafficRecord single = batch.get(0);
            if (Integer.valueOf(999).equals(single.getFlowCount())) {
                throw new RuntimeException("simulated single-row constraint error");
            }
            persistedFlows.add(single.getFlowCount());
            return 1;
        });

        TrafficIngestService service = new TrafficIngestService(
                trafficRecordMapper, roadStationMapper, cacheAndLockService,
                Runnable::run, 20, 200, 500L, false);

        service.ingestBatch(List.of(
                item("JN-001", "2026-12-21 14:00:00", 600, "38.0"),
                item("JN-001", "2026-12-21 14:15:00", 999, "28.0"),
                item("JN-001", "2026-12-21 14:30:00", 700, "36.0")
        ), false);

        int flushed = service.drainAndFlush();
        assertEquals(2, flushed);
        assertEquals(List.of(600, 700), persistedFlows);

        Map<String, Object> stats = service.getStats();
        assertEquals(2L, stats.get("flushedCount"));
        assertEquals(1L, stats.get("failedCount"));
        assertEquals(0, stats.get("queueSize"));
        assertEquals(20, stats.get("availablePermits"));
    }

    @Test
    void invalidateStationCacheForcesReloadOnNextBatch() {
        when(roadStationMapper.selectList(null))
                .thenReturn(List.of(station1))
                .thenReturn(List.of(station1, station2));

        TrafficIngestService service = new TrafficIngestService(
                trafficRecordMapper, roadStationMapper, cacheAndLockService,
                Runnable::run, 20, 200, 500L, false);

        service.ingestBatch(List.of(item("JN-001", "2026-12-21 15:00:00", 500, "40.0")), false);
        verify(roadStationMapper, times(1)).selectList(null);

        service.invalidateStationCache();
        service.ingestBatch(List.of(item("JN-002", "2026-12-21 15:05:00", 650, "34.0")), false);
        verify(roadStationMapper, times(2)).selectList(null);
    }

    private TrafficIngestService.IngestRecordItem item(String code, String time, int flow, String speed) {
        TrafficIngestService.IngestRecordItem item = new TrafficIngestService.IngestRecordItem();
        item.setStationCode(code);
        item.setRecordTime(time);
        item.setFlowCount(flow);
        item.setAvgSpeed(new BigDecimal(speed));
        item.setOccupancy(BigDecimal.valueOf(30.0));
        return item;
    }
}
