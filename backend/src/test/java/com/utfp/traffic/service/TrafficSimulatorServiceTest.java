package com.utfp.traffic.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.controller.StationController;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TrafficSimulatorServiceTest {

    @Mock
    private RoadStationMapper stationMapper;
    @Mock
    private TrafficRecordMapper recordMapper;
    @Mock
    private CongestionAlertMapper alertMapper;

    private CacheAndLockService cacheAndLockService;
    private RecordingAlertEventBus alertEventBus;
    private TrafficSimulatorService service;

    @BeforeEach
    void setUp() {
        cacheAndLockService = createLocalCacheService();
        alertEventBus = new RecordingAlertEventBus(cacheAndLockService);
        Random fixedRng = new Random(42L);
        service = new TrafficSimulatorService(
                stationMapper, recordMapper, alertMapper, cacheAndLockService, alertEventBus,
                TrafficSimulatorService.DEFAULT_MAX_TICKS, () -> fixedRng);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Test
    void stepOnceAdvances15MinutesAndProducesValidPhysicalMetrics() {
        seedDashboardCaches();

        RoadStation s1 = station(1L, "经十路泉城广场卡口", 1200, "25.00");
        RoadStation s2 = station(2L, "二环西路匡山立交", 1000, "35.00");
        when(stationMapper.selectList(any())).thenReturn(List.of(s1, s2));

        TrafficRecord latestS1 = record(100L, 1L, LocalDateTime.of(2026, 12, 20, 8, 0, 0), 1300);
        // s2 无历史记录时应按当前时刻向下对齐 15 分钟整点
        when(recordMapper.selectPage(any(), any())).thenReturn(pageOf(latestS1), pageOf());

        AtomicLong idSeq = new AtomicLong(1000L);
        when(recordMapper.insert(any(TrafficRecord.class))).thenAnswer(inv -> {
            TrafficRecord rec = inv.getArgument(0);
            rec.setId(idSeq.incrementAndGet());
            return 1;
        });

        TrafficSimulatorService.StepResult result = service.stepOnce(false);

        assertEquals(2, result.recordsInserted());
        assertEquals(0, result.alertsCreated());
        assertEquals(1, result.status().ticksExecuted());
        assertEquals(2, result.status().totalRecordsInserted());
        assertEquals(2, result.status().trackedSimulatedRecords());
        assertNotNull(result.status().lastTickAt());

        ArgumentCaptor<TrafficRecord> captor = ArgumentCaptor.forClass(TrafficRecord.class);
        verify(recordMapper, times(2)).insert(captor.capture());
        List<TrafficRecord> inserted = captor.getAllValues();

        TrafficRecord rec1 = inserted.get(0);
        assertEquals(1L, rec1.getStationId());
        assertEquals(LocalDateTime.of(2026, 12, 20, 8, 15, 0), rec1.getRecordTime());
        assertValidMetrics(rec1, s1);

        TrafficRecord rec2 = inserted.get(1);
        assertEquals(2L, rec2.getStationId());
        assertEquals(0, rec2.getRecordTime().getMinute() % 15);
        assertEquals(0, rec2.getRecordTime().getSecond());
        assertEquals(0, rec2.getRecordTime().getNano());
        assertValidMetrics(rec2, s2);

        assertDashboardCachesEvicted();
        assertEquals(1, alertEventBus.trafficUpdates.size());
        RecordedTrafficUpdate update = alertEventBus.trafficUpdates.get(0);
        assertEquals(result.virtualTime(), update.virtualTime());
        assertEquals(2, update.recordsInserted());
        assertEquals(0, update.alertsCreated());
    }

    @Test
    void stepOnceCreatesRealtimeAlertWithPrefixAndSkipsDuplicatePendingAlerts() {
        RoadStation s1 = station(1L, "经十路泉城广场卡口", 1000, "25.00");
        RoadStation s2 = station(2L, "历山路解放桥监测点", 1000, "25.00");
        when(stationMapper.selectList(any())).thenReturn(List.of(s1, s2));

        // 08:15 早高峰 + 高基线流量，确保两站均判定为拥堵 (congestionLevel == 2)
        TrafficRecord latestS1 = record(10L, 1L, LocalDateTime.of(2026, 12, 20, 8, 0, 0), 1450);
        TrafficRecord latestS2 = record(11L, 2L, LocalDateTime.of(2026, 12, 20, 8, 0, 0), 1450);
        when(recordMapper.selectPage(any(), any())).thenReturn(pageOf(latestS1), pageOf(latestS2));

        AtomicLong recId = new AtomicLong(2000L);
        when(recordMapper.insert(any(TrafficRecord.class))).thenAnswer(inv -> {
            TrafficRecord rec = inv.getArgument(0);
            rec.setId(recId.incrementAndGet());
            return 1;
        });

        // s1 无待处理 REALTIME 工单；s2 已存在 1 条待处理 REALTIME 工单
        when(alertMapper.selectCount(any())).thenReturn(0L, 1L);
        when(alertMapper.insert(any(CongestionAlert.class))).thenAnswer(inv -> {
            CongestionAlert alert = inv.getArgument(0);
            alert.setId(501L);
            return 1;
        });

        TrafficSimulatorService.StepResult result = service.stepOnce(true);

        assertEquals(2, result.recordsInserted());
        assertEquals(1, result.alertsCreated());
        assertEquals(1, result.status().totalAlertsCreated());
        assertEquals(1, result.status().trackedSimulatedAlerts());

        ArgumentCaptor<CongestionAlert> alertCaptor = ArgumentCaptor.forClass(CongestionAlert.class);
        verify(alertMapper, times(1)).insert(alertCaptor.capture());
        CongestionAlert created = alertCaptor.getValue();
        assertEquals(1L, created.getStationId());
        assertEquals("REALTIME", created.getAlertType());
        assertEquals(2, created.getSeverity());
        assertEquals(0, created.getStatus());
        assertTrue(created.getMessage().startsWith("[实时模拟采集]"));

        assertEquals(1, alertEventBus.alertEvents.size());
        RecordedAlertEvent alertEvt = alertEventBus.alertEvents.get(0);
        assertEquals("ALERT_CREATED", alertEvt.eventType());
        assertEquals(501L, alertEvt.alertId());
        assertEquals(1L, alertEvt.stationId());
        assertEquals("经十路泉城广场卡口", alertEvt.stationName());
        assertEquals(created.getMessage(), alertEvt.message());

        assertEquals(1, alertEventBus.trafficUpdates.size());
        assertEquals("2026-12-20 08:15:00", alertEventBus.trafficUpdates.get(0).virtualTime());
        assertEquals(2, alertEventBus.trafficUpdates.get(0).recordsInserted());
        assertEquals(1, alertEventBus.trafficUpdates.get(0).alertsCreated());
    }

    @Test
    void simulatorAutoStopsWhenMaxTicksReached() {
        service.shutdown();
        service = new TrafficSimulatorService(
                stationMapper, recordMapper, alertMapper, cacheAndLockService, alertEventBus,
                2, () -> new Random(7L));

        RoadStation s1 = station(1L, "经十路泉城广场卡口", 1200, "25.00");
        when(stationMapper.selectList(any())).thenReturn(List.of(s1));
        when(recordMapper.selectPage(any(), any())).thenReturn(
                pageOf(record(1L, 1L, LocalDateTime.of(2026, 12, 20, 8, 0, 0), 900)),
                pageOf(record(2L, 1L, LocalDateTime.of(2026, 12, 20, 8, 15, 0), 950)));
        AtomicLong recId = new AtomicLong(3000L);
        when(recordMapper.insert(any(TrafficRecord.class))).thenAnswer(inv -> {
            TrafficRecord rec = inv.getArgument(0);
            rec.setId(recId.incrementAndGet());
            return 1;
        });

        TrafficSimulatorService.SimulatorStatus started = service.start(60, false);
        assertTrue(started.running());
        assertEquals(2, started.maxTicks());

        TrafficSimulatorService.StepResult tick1 = service.stepOnce(false);
        assertEquals(1, tick1.status().ticksExecuted());
        assertTrue(tick1.status().running());

        TrafficSimulatorService.StepResult tick2 = service.stepOnce(false);
        assertEquals(2, tick2.status().ticksExecuted());
        assertFalse(tick2.status().running(), "达到 maxTicks 上限后应自动停止");

        // 达到上限后继续调用 stepOnce 不再写入新记录
        TrafficSimulatorService.StepResult tick3 = service.stepOnce(false);
        assertEquals(0, tick3.recordsInserted());
        assertEquals(2, tick3.status().ticksExecuted());
        assertFalse(tick3.status().running());
        verify(recordMapper, times(2)).insert(any(TrafficRecord.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void resetDeletesOnlyTrackedSimulatedIdsAndPreservesSeedData() {
        RoadStation s1 = station(1L, "经十路泉城广场卡口", 1000, "25.00");
        when(stationMapper.selectList(any())).thenReturn(List.of(s1));

        TrafficRecord seedLatest = record(50L, 1L, LocalDateTime.of(2026, 12, 20, 8, 0, 0), 1450);
        TrafficRecord simTick1 = record(9001L, 1L, LocalDateTime.of(2026, 12, 20, 8, 15, 0), 1480);
        // 第1次查询(start查状态) -> seedLatest；第2次(tick1) -> seedLatest；第3次(tick2) -> simTick1；第4次(reset后查库) -> seedLatest
        when(recordMapper.selectPage(any(), any())).thenReturn(
                pageOf(seedLatest), pageOf(seedLatest), pageOf(simTick1), pageOf(seedLatest));

        AtomicLong recId = new AtomicLong(9000L);
        when(recordMapper.insert(any(TrafficRecord.class))).thenAnswer(inv -> {
            TrafficRecord rec = inv.getArgument(0);
            rec.setId(recId.incrementAndGet());
            return 1;
        });

        // 第1轮创建模拟预警 8001；第2轮存在待处理预警不再重复创建
        when(alertMapper.selectCount(any())).thenReturn(0L, 1L);
        when(alertMapper.insert(any(CongestionAlert.class))).thenAnswer(inv -> {
            CongestionAlert alert = inv.getArgument(0);
            alert.setId(8001L);
            return 1;
        });

        when(alertMapper.deleteByIds(anyCollection())).thenReturn(1);
        when(recordMapper.deleteByIds(anyCollection())).thenReturn(2);

        service.start(60, true);
        service.stepOnce(true);
        service.stepOnce(true);
        seedDashboardCaches();

        TrafficSimulatorService.ResetResult reset = service.resetSimulatedData();

        assertEquals(2, reset.deletedRecords());
        assertEquals(1, reset.deletedAlerts());
        assertFalse(reset.status().running());
        assertEquals(0, reset.status().ticksExecuted());
        assertEquals(0, reset.status().totalRecordsInserted());
        assertEquals(0, reset.status().totalAlertsCreated());
        assertEquals(0, reset.status().trackedSimulatedRecords());
        assertEquals(0, reset.status().trackedSimulatedAlerts());
        assertEquals("2026-12-20 08:00:00", reset.status().lastVirtualTime());
        assertNull(reset.status().lastTickAt());

        ArgumentCaptor<Collection<Long>> alertIdsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(alertMapper, times(1)).deleteByIds(alertIdsCaptor.capture());
        assertEquals(Set.of(8001L), Set.copyOf(alertIdsCaptor.getValue()));

        ArgumentCaptor<Collection<Long>> recordIdsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(recordMapper, times(1)).deleteByIds(recordIdsCaptor.capture());
        assertEquals(Set.of(9001L, 9002L), Set.copyOf(recordIdsCaptor.getValue()));

        // 严禁调用无条件或条件批量删除以免误删种子数据与手动 CSV 数据
        verify(recordMapper, never()).delete(any());
        verify(alertMapper, never()).delete(any());
        assertDashboardCachesEvicted();

        RecordedTrafficUpdate lastUpdate = alertEventBus.trafficUpdates.get(alertEventBus.trafficUpdates.size() - 1);
        assertEquals("2026-12-20 08:00:00", lastUpdate.virtualTime());
        assertEquals(0, lastUpdate.recordsInserted());
        assertEquals(0, lastUpdate.alertsCreated());
    }

    @Test
    void startClampsIntervalAndSmoothlyUpdatesRunningConfiguration() {
        TrafficSimulatorService.SimulatorStatus s1 = service.start(1, true);
        assertTrue(s1.running());
        assertEquals(TrafficSimulatorService.MIN_INTERVAL_SECONDS, s1.intervalSeconds());
        assertTrue(s1.generateAlerts());

        TrafficSimulatorService.SimulatorStatus s2 = service.start(120, false);
        assertTrue(s2.running());
        assertEquals(TrafficSimulatorService.MAX_INTERVAL_SECONDS, s2.intervalSeconds());
        assertFalse(s2.generateAlerts());

        TrafficSimulatorService.SimulatorStatus stopped = service.stop();
        assertFalse(stopped.running());
        assertEquals(TrafficSimulatorService.MAX_INTERVAL_SECONDS, stopped.intervalSeconds());
    }

    @Test
    @SuppressWarnings("unchecked")
    void alertEventBusPublishesTrafficUpdatedPayloadToAlertsTopic() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Message<?>> capturedMsg = new AtomicReference<>();
        MessageChannel channel = new MessageChannel() {
            @Override
            public boolean send(Message<?> message) {
                capturedMsg.set(message);
                latch.countDown();
                return true;
            }

            @Override
            public boolean send(Message<?> message, long timeout) {
                return send(message);
            }
        };
        SimpMessagingTemplate template = new SimpMessagingTemplate(channel);
        AlertEventBus realBus = new AlertEventBus(cacheAndLockService, template);

        realBus.publishTrafficUpdated("2026-12-20 08:15:00", 8, 1);

        assertTrue(latch.await(5, TimeUnit.SECONDS), "应异步广播 TRAFFIC_UPDATED 消息");
        Message<?> msg = capturedMsg.get();
        assertNotNull(msg);
        assertEquals(AlertEventBus.WS_TOPIC, msg.getHeaders().get("simpDestination"));
        assertInstanceOf(Map.class, msg.getPayload());
        Map<String, Object> payload = (Map<String, Object>) msg.getPayload();
        assertEquals("TRAFFIC_UPDATED", payload.get("eventType"));
        assertEquals("2026-12-20 08:15:00", payload.get("virtualTime"));
        assertEquals(8, payload.get("recordsInserted"));
        assertEquals(1, payload.get("alertsCreated"));
        assertNotNull(payload.get("timestamp"));
        // publishedCount 在 convertAndSend 之后累加，等待短暂片刻确保完成
        long deadline = System.currentTimeMillis() + 2000;
        while (realBus.getPublishedCount() < 1 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1L, realBus.getPublishedCount());
    }

    private void seedDashboardCaches() {
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_SUMMARY, "{\"cached\":true}", Duration.ofSeconds(30));
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_MAP_STATIONS, "[]", Duration.ofSeconds(30));
        cacheAndLockService.putCache(DashboardController.CACHE_KEY_DISTRICT_RANKING, "[]", Duration.ofSeconds(30));
    }

    private void assertDashboardCachesEvicted() {
        assertNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_SUMMARY));
        assertNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_MAP_STATIONS));
        assertNull(cacheAndLockService.getCache(DashboardController.CACHE_KEY_DISTRICT_RANKING));
    }

    private CacheAndLockService createLocalCacheService() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        return new CacheAndLockService(emptyProvider, false);
    }

    private void assertValidMetrics(TrafficRecord rec, RoadStation station) {
        assertNotNull(rec.getFlowCount());
        assertTrue(rec.getFlowCount() > 0);
        assertNotNull(rec.getAvgSpeed());
        assertTrue(rec.getAvgSpeed().compareTo(BigDecimal.ZERO) > 0);
        assertEquals(2, rec.getAvgSpeed().scale());
        assertNotNull(rec.getOccupancy());
        assertTrue(rec.getOccupancy().compareTo(BigDecimal.ZERO) >= 0);
        assertTrue(rec.getOccupancy().compareTo(BigDecimal.valueOf(98)) <= 0);
        assertEquals(2, rec.getOccupancy().scale());

        int expectedLevel = StationController.evaluateCongestionLevel(
                rec.getFlowCount(), rec.getAvgSpeed(), station.getFlowThreshold(), station.getSpeedThreshold());
        assertEquals(expectedLevel, rec.getCongestionLevel());
    }

    private RoadStation station(Long id, String name, int flowThreshold, String speedThreshold) {
        RoadStation s = new RoadStation();
        s.setId(id);
        s.setStationCode("JN-00" + id);
        s.setStationName(name);
        s.setDistrict("历下区");
        s.setFlowThreshold(flowThreshold);
        s.setSpeedThreshold(new BigDecimal(speedThreshold));
        s.setStatus(1);
        return s;
    }

    private Page<TrafficRecord> pageOf(TrafficRecord... records) {
        Page<TrafficRecord> page = Page.of(1, 1, false);
        page.setRecords(List.of(records));
        return page;
    }

    private TrafficRecord record(Long id, Long stationId, LocalDateTime time, int flowCount) {
        TrafficRecord r = new TrafficRecord();
        r.setId(id);
        r.setStationId(stationId);
        r.setRecordTime(time);
        r.setFlowCount(flowCount);
        r.setAvgSpeed(BigDecimal.valueOf(24.0));
        r.setOccupancy(BigDecimal.valueOf(58.0));
        r.setCongestionLevel(2);
        return r;
    }

    private record RecordedAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {}

    private record RecordedTrafficUpdate(String virtualTime, int recordsInserted, int alertsCreated) {}

    private static class RecordingAlertEventBus extends AlertEventBus {
        final List<RecordedAlertEvent> alertEvents = new CopyOnWriteArrayList<>();
        final List<RecordedTrafficUpdate> trafficUpdates = new CopyOnWriteArrayList<>();

        RecordingAlertEventBus(CacheAndLockService cacheAndLockService) {
            super(cacheAndLockService, null);
        }

        @Override
        public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
            alertEvents.add(new RecordedAlertEvent(eventType, alertId, stationId, stationName, message));
        }

        @Override
        public void publishTrafficUpdated(String virtualTime, int recordsInserted, int alertsCreated) {
            trafficUpdates.add(new RecordedTrafficUpdate(virtualTime, recordsInserted, alertsCreated));
        }
    }
}
