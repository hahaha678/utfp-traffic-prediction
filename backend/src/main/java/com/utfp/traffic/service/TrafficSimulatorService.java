package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.controller.StationController;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 模拟实时采集引擎（Traffic Stream Simulator）：
 * 默认处于关闭状态（running=false），由前端或接口显式启动或单步触发。
 * 支持双峰时段动量流量生成、物理联动速度/占有率计算、防重实时预警推送与模拟数据精准回滚清理。
 */
@Service
public class TrafficSimulatorService {
    private static final Logger log = LoggerFactory.getLogger(TrafficSimulatorService.class);

    public static final int DEFAULT_INTERVAL_SECONDS = 5;
    public static final int MIN_INTERVAL_SECONDS = 2;
    public static final int MAX_INTERVAL_SECONDS = 60;
    public static final int DEFAULT_MAX_TICKS = 200;
    private static final int DELETE_BATCH_SIZE = 500;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final int maxTicks;
    private final Supplier<Random> randomSupplier;

    private final ScheduledExecutorService scheduler;
    private final Object controlLock = new Object();

    private final Set<Long> simulatedRecordIds = ConcurrentHashMap.newKeySet();
    private final Set<Long> simulatedAlertIds = ConcurrentHashMap.newKeySet();

    private volatile boolean running = false;
    private volatile int intervalSeconds = DEFAULT_INTERVAL_SECONDS;
    private volatile boolean generateAlerts = true;
    private volatile int ticksExecuted = 0;
    private volatile int totalRecordsInserted = 0;
    private volatile int totalAlertsCreated = 0;
    private volatile String lastVirtualTime = null;
    private volatile String lastTickAt = null;
    private ScheduledFuture<?> scheduledFuture = null;

    @Autowired
    public TrafficSimulatorService(RoadStationMapper stationMapper,
                                   TrafficRecordMapper recordMapper,
                                   CongestionAlertMapper alertMapper,
                                   CacheAndLockService cacheAndLockService,
                                   AlertEventBus alertEventBus) {
        this(stationMapper, recordMapper, alertMapper, cacheAndLockService, alertEventBus,
                DEFAULT_MAX_TICKS, ThreadLocalRandom::current);
    }

    TrafficSimulatorService(RoadStationMapper stationMapper,
                            TrafficRecordMapper recordMapper,
                            CongestionAlertMapper alertMapper,
                            CacheAndLockService cacheAndLockService,
                            AlertEventBus alertEventBus,
                            int maxTicks,
                            Supplier<Random> randomSupplier) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.maxTicks = Math.max(1, maxTicks);
        this.randomSupplier = randomSupplier != null ? randomSupplier : ThreadLocalRandom::current;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "utfp-traffic-simulator");
            t.setDaemon(true);
            return t;
        });
    }

    public SimulatorStatus getStatus() {
        String virtualTime = resolveLastVirtualTime();
        return buildStatusSnapshot(virtualTime);
    }

    public SimulatorStatus start(Integer requestedIntervalSeconds, Boolean requestedGenerateAlerts) {
        synchronized (controlLock) {
            int targetInterval = requestedIntervalSeconds != null
                    ? clampInterval(requestedIntervalSeconds)
                    : this.intervalSeconds;
            boolean targetGenerateAlerts = requestedGenerateAlerts != null
                    ? requestedGenerateAlerts
                    : this.generateAlerts;

            this.generateAlerts = targetGenerateAlerts;

            if (this.ticksExecuted >= this.maxTicks) {
                log.warn("模拟采集已达到最大轮次上限({})，自动保持停止状态，请先重置模拟数据", this.maxTicks);
                this.intervalSeconds = targetInterval;
                stopInternal();
                return buildStatusSnapshot(resolveLastVirtualTime());
            }

            boolean taskAlive = this.scheduledFuture != null
                    && !this.scheduledFuture.isCancelled()
                    && !this.scheduledFuture.isDone();

            if (this.running && taskAlive) {
                if (targetInterval != this.intervalSeconds) {
                    this.scheduledFuture.cancel(false);
                    this.intervalSeconds = targetInterval;
                    this.scheduledFuture = scheduler.scheduleWithFixedDelay(
                            this::runScheduledTick, targetInterval, targetInterval, TimeUnit.SECONDS);
                    log.info("模拟实时采集引擎已平滑重建定时任务: interval={}s, generateAlerts={}",
                            targetInterval, targetGenerateAlerts);
                } else {
                    log.info("模拟实时采集引擎已在运行中，已更新配置: interval={}s, generateAlerts={}",
                            this.intervalSeconds, targetGenerateAlerts);
                }
            } else {
                if (this.scheduledFuture != null) {
                    this.scheduledFuture.cancel(false);
                }
                this.intervalSeconds = targetInterval;
                this.running = true;
                this.scheduledFuture = scheduler.scheduleWithFixedDelay(
                        this::runScheduledTick, targetInterval, targetInterval, TimeUnit.SECONDS);
                log.info("模拟实时采集引擎已启动: interval={}s, generateAlerts={}, maxTicks={}",
                        targetInterval, targetGenerateAlerts, this.maxTicks);
            }

            return buildStatusSnapshot(resolveLastVirtualTime());
        }
    }

    public SimulatorStatus stop() {
        synchronized (controlLock) {
            stopInternal();
            log.info("模拟实时采集引擎已停止: ticksExecuted={}, totalRecordsInserted={}",
                    this.ticksExecuted, this.totalRecordsInserted);
            return buildStatusSnapshot(resolveLastVirtualTime());
        }
    }

    public StepResult stepOnce(Boolean generateAlertsOverride) {
        synchronized (controlLock) {
            if (this.ticksExecuted >= this.maxTicks) {
                stopInternal();
                String currentVirtualTime = resolveLastVirtualTime();
                log.info("模拟实时采集已达到最大轮次上限({})，停止继续推进", this.maxTicks);
                return new StepResult(buildStatusSnapshot(currentVirtualTime), currentVirtualTime, 0, 0);
            }

            boolean effectiveGenerateAlerts = generateAlertsOverride != null
                    ? generateAlertsOverride
                    : this.generateAlerts;

            List<RoadStation> stations = stationMapper.selectList(
                    new LambdaQueryWrapper<RoadStation>()
                            .eq(RoadStation::getStatus, 1)
                            .orderByAsc(RoadStation::getId));

            int recordsInserted = 0;
            int alertsCreated = 0;
            LocalDateTime maxVirtualTime = null;
            Random rng = randomSupplier.get();

            if (stations != null) {
                for (RoadStation station : stations) {
                    TrafficRecord latest = findLatestRecordByStation(station.getId());

                    LocalDateTime nextTime = computeNextRecordTime(latest);
                    int flowThreshold = (station.getFlowThreshold() != null && station.getFlowThreshold() > 0)
                            ? station.getFlowThreshold()
                            : 1200;
                    BigDecimal speedThreshold = (station.getSpeedThreshold() != null
                            && station.getSpeedThreshold().compareTo(BigDecimal.ZERO) > 0)
                            ? station.getSpeedThreshold()
                            : BigDecimal.valueOf(25.0);

                    int flowCount = generateFlowCount(nextTime, flowThreshold, latest, rng);
                    double loadRatio = (double) flowCount / flowThreshold;
                    BigDecimal avgSpeed = computeAvgSpeed(loadRatio, rng);
                    BigDecimal occupancy = computeOccupancy(loadRatio, rng);
                    int congestionLevel = StationController.evaluateCongestionLevel(
                            flowCount, avgSpeed, flowThreshold, speedThreshold);

                    TrafficRecord rec = new TrafficRecord();
                    rec.setStationId(station.getId());
                    rec.setRecordTime(nextTime);
                    rec.setFlowCount(flowCount);
                    rec.setAvgSpeed(avgSpeed);
                    rec.setOccupancy(occupancy);
                    rec.setCongestionLevel(congestionLevel);

                    try {
                        recordMapper.insert(rec);
                    } catch (DataIntegrityViolationException ex) {
                        log.debug("模拟记录时间戳与库内记录冲突，已跳过: stationId={}, recordTime={}",
                                station.getId(), nextTime);
                        continue;
                    }

                    recordsInserted++;
                    if (rec.getId() != null) {
                        simulatedRecordIds.add(rec.getId());
                    }
                    if (maxVirtualTime == null || nextTime.isAfter(maxVirtualTime)) {
                        maxVirtualTime = nextTime;
                    }

                    if (effectiveGenerateAlerts && congestionLevel == 2) {
                        Long pendingCount = alertMapper.selectCount(new LambdaQueryWrapper<CongestionAlert>()
                                .eq(CongestionAlert::getStationId, station.getId())
                                .eq(CongestionAlert::getAlertType, "REALTIME")
                                .eq(CongestionAlert::getStatus, 0));
                        if (pendingCount == null || pendingCount == 0L) {
                            CongestionAlert alert = new CongestionAlert();
                            alert.setStationId(station.getId());
                            alert.setAlertType("REALTIME");
                            alert.setSeverity(2);
                            String msg = String.format(
                                    "[实时模拟采集] %s 流量达 %d 辆/h（阈值 %d），均速 %.1f km/h（阈值 %.1f km/h），触发实时拥堵预警。",
                                    station.getStationName(), flowCount, flowThreshold,
                                    avgSpeed.doubleValue(), speedThreshold.doubleValue());
                            if (msg.length() > 255) {
                                msg = msg.substring(0, 255);
                            }
                            alert.setMessage(msg);
                            alert.setStatus(0);
                            alertMapper.insert(alert);
                            alertsCreated++;
                            if (alert.getId() != null) {
                                simulatedAlertIds.add(alert.getId());
                            }
                            alertEventBus.publishAlertEvent(
                                    "ALERT_CREATED", alert.getId(), station.getId(), station.getStationName(), msg);
                        }
                    }
                }
            }

            this.ticksExecuted++;
            this.totalRecordsInserted += recordsInserted;
            this.totalAlertsCreated += alertsCreated;
            if (maxVirtualTime != null) {
                this.lastVirtualTime = maxVirtualTime.format(DT_FMT);
            }
            this.lastTickAt = LocalDateTime.now().format(DT_FMT);

            if (this.ticksExecuted >= this.maxTicks) {
                stopInternal();
                log.info("模拟实时采集已达到最大轮次上限({})，已自动停止", this.maxTicks);
            }

            evictDashboardCaches();
            String currentVirtualTime = resolveLastVirtualTime();
            alertEventBus.publishTrafficUpdated(currentVirtualTime, recordsInserted, alertsCreated);

            return new StepResult(buildStatusSnapshot(currentVirtualTime), currentVirtualTime, recordsInserted, alertsCreated);
        }
    }

    public ResetResult resetSimulatedData() {
        synchronized (controlLock) {
            stopInternal();

            int deletedAlerts = deleteAlertsByTrackedIds(new ArrayList<>(simulatedAlertIds));
            int deletedRecords = deleteRecordsByTrackedIds(new ArrayList<>(simulatedRecordIds));

            simulatedAlertIds.clear();
            simulatedRecordIds.clear();
            this.ticksExecuted = 0;
            this.totalRecordsInserted = 0;
            this.totalAlertsCreated = 0;
            this.lastVirtualTime = null;
            this.lastTickAt = null;

            evictDashboardCaches();
            String currentVirtualTime = queryLatestDbRecordTime();
            alertEventBus.publishTrafficUpdated(currentVirtualTime, 0, 0);

            log.info("模拟数据已精准重置: deletedRecords={}, deletedAlerts={}", deletedRecords, deletedAlerts);
            return new ResetResult(buildStatusSnapshot(currentVirtualTime), deletedRecords, deletedAlerts);
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (controlLock) {
            stopInternal();
        }
        scheduler.shutdownNow();
    }

    private void runScheduledTick() {
        try {
            synchronized (controlLock) {
                if (!this.running) {
                    return;
                }
                stepOnce(null);
            }
        } catch (Exception ex) {
            log.warn("定时模拟采集轮次执行异常: {}", ex.getMessage(), ex);
        }
    }

    private void stopInternal() {
        this.running = false;
        if (this.scheduledFuture != null) {
            this.scheduledFuture.cancel(false);
            this.scheduledFuture = null;
        }
    }

    private int deleteAlertsByTrackedIds(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        int totalDeleted = 0;
        for (int i = 0; i < ids.size(); i += DELETE_BATCH_SIZE) {
            Collection<Long> batch = ids.subList(i, Math.min(i + DELETE_BATCH_SIZE, ids.size()));
            totalDeleted += alertMapper.deleteByIds(batch);
        }
        return totalDeleted;
    }

    private int deleteRecordsByTrackedIds(List<Long> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        int totalDeleted = 0;
        for (int i = 0; i < ids.size(); i += DELETE_BATCH_SIZE) {
            Collection<Long> batch = ids.subList(i, Math.min(i + DELETE_BATCH_SIZE, ids.size()));
            totalDeleted += recordMapper.deleteByIds(batch);
        }
        return totalDeleted;
    }

    private LocalDateTime computeNextRecordTime(TrafficRecord latest) {
        if (latest != null && latest.getRecordTime() != null) {
            return latest.getRecordTime().plusMinutes(15);
        }
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        int flooredMinute = (now.getMinute() / 15) * 15;
        return now.withMinute(flooredMinute);
    }

    static double computeTargetLoadRatio(LocalDateTime time) {
        double h = time.getHour() + time.getMinute() / 60.0;
        if (h >= 1.0 && h < 5.0) {
            // 夜间低谷 (01:00 - 05:00)
            return 0.18;
        }
        if (h >= 5.0 && h < 7.5) {
            // 早高峰前爬坡 (05:00 - 07:30)
            double progress = (h - 5.0) / 2.5;
            return 0.18 + progress * (0.98 - 0.18);
        }
        if (h >= 7.5 && h <= 9.0) {
            // 早高峰 (07:30 - 09:00)
            double phase = (h - 7.5) / 1.5;
            return 0.98 + 0.20 * Math.sin(Math.PI * phase);
        }
        if (h > 9.0 && h < 11.0) {
            // 早高峰回落 (09:00 - 11:00)
            double progress = (h - 9.0) / 2.0;
            return 0.98 - progress * (0.98 - 0.66);
        }
        if (h >= 11.0 && h < 15.5) {
            // 日间平峰 (11:00 - 15:30)
            double lunchWave = 0.04 * Math.sin(Math.PI * (h - 11.0) / 4.5);
            return 0.66 + lunchWave;
        }
        if (h >= 15.5 && h < 17.0) {
            // 晚高峰前爬坡 (15:30 - 17:00)
            double progress = (h - 15.5) / 1.5;
            return 0.68 + progress * (1.00 - 0.68);
        }
        if (h >= 17.0 && h <= 18.5) {
            // 晚高峰 (17:00 - 18:30)
            double phase = (h - 17.0) / 1.5;
            return 1.00 + 0.22 * Math.sin(Math.PI * phase);
        }
        if (h > 18.5 && h < 21.5) {
            // 晚间回落 (18:30 - 21:30)
            double progress = (h - 18.5) / 3.0;
            return 1.00 - progress * (1.00 - 0.28);
        }
        // 深夜过渡 (21:30 - 01:00)
        double normalized = h >= 21.5 ? (h - 21.5) / 3.5 : (h + 2.5) / 3.5;
        return 0.28 - normalized * (0.28 - 0.18);
    }

    private int generateFlowCount(LocalDateTime nextTime, int flowThreshold, TrafficRecord latest, Random rng) {
        double targetFlow = flowThreshold * computeTargetLoadRatio(nextTime);
        double prevFlow = (latest != null && latest.getFlowCount() != null && latest.getFlowCount() > 0)
                ? latest.getFlowCount()
                : targetFlow;
        double noise = (rng.nextDouble() * 2.0 - 1.0) * 0.06 * flowThreshold;
        double smoothed = 0.65 * prevFlow + 0.35 * targetFlow + noise;

        int minFlow = Math.max(20, (int) Math.round(flowThreshold * 0.08));
        int maxFlow = (int) Math.round(flowThreshold * 1.60);
        int rounded = (int) Math.round(smoothed);
        return Math.max(minFlow, Math.min(maxFlow, rounded));
    }

    private BigDecimal computeAvgSpeed(double loadRatio, Random rng) {
        double jitter = (rng.nextDouble() * 2.0 - 1.0) * 1.5;
        double rawSpeed = 58.0 - loadRatio * 34.0 + jitter;
        double clamped = Math.max(8.0, Math.min(68.0, rawSpeed));
        return BigDecimal.valueOf(clamped).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal computeOccupancy(double loadRatio, Random rng) {
        double jitter = (rng.nextDouble() * 2.0 - 1.0) * 1.8;
        double rawOccupancy = loadRatio * 58.0 + jitter;
        double clamped = Math.max(0.0, Math.min(98.0, rawOccupancy));
        return BigDecimal.valueOf(clamped).setScale(2, RoundingMode.HALF_UP);
    }

    private int clampInterval(int seconds) {
        return Math.max(MIN_INTERVAL_SECONDS, Math.min(MAX_INTERVAL_SECONDS, seconds));
    }

    private void evictDashboardCaches() {
        cacheAndLockService.evictCache(
                DashboardService.CACHE_KEY_SUMMARY,
                DashboardService.CACHE_KEY_MAP_STATIONS,
                DashboardService.CACHE_KEY_DISTRICT_RANKING);
    }

    private String resolveLastVirtualTime() {
        if (this.lastVirtualTime != null) {
            return this.lastVirtualTime;
        }
        return queryLatestDbRecordTime();
    }

    private TrafficRecord findLatestRecordByStation(Long stationId) {
        Page<TrafficRecord> page = recordMapper.selectPage(
                Page.of(1, 1, false),
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, stationId)
                        .orderByDesc(TrafficRecord::getRecordTime));
        if (page == null || page.getRecords() == null || page.getRecords().isEmpty()) {
            return null;
        }
        return page.getRecords().get(0);
    }

    private String queryLatestDbRecordTime() {
        Page<TrafficRecord> page = recordMapper.selectPage(
                Page.of(1, 1, false),
                new LambdaQueryWrapper<TrafficRecord>()
                        .orderByDesc(TrafficRecord::getRecordTime));
        TrafficRecord latest = (page != null && page.getRecords() != null && !page.getRecords().isEmpty())
                ? page.getRecords().get(0)
                : null;
        if (latest != null && latest.getRecordTime() != null) {
            return latest.getRecordTime().format(DT_FMT);
        }
        return null;
    }

    private SimulatorStatus buildStatusSnapshot(String virtualTime) {
        return new SimulatorStatus(
                this.running,
                this.intervalSeconds,
                this.generateAlerts,
                this.ticksExecuted,
                this.maxTicks,
                this.totalRecordsInserted,
                this.totalAlertsCreated,
                this.simulatedRecordIds.size(),
                this.simulatedAlertIds.size(),
                virtualTime,
                this.lastTickAt
        );
    }

    public record SimulatorStatus(
            boolean running,
            int intervalSeconds,
            boolean generateAlerts,
            int ticksExecuted,
            int maxTicks,
            int totalRecordsInserted,
            int totalAlertsCreated,
            int trackedSimulatedRecords,
            int trackedSimulatedAlerts,
            String lastVirtualTime,
            String lastTickAt
    ) {}

    public record StepResult(
            SimulatorStatus status,
            String virtualTime,
            int recordsInserted,
            int alertsCreated
    ) {}

    public record ResetResult(
            SimulatorStatus status,
            int deletedRecords,
            int deletedAlerts
    ) {}
}
