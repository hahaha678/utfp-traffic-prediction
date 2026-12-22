package com.utfp.traffic.service;

import com.utfp.traffic.common.TooManyRequestsException;
import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.controller.StationController;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.ingest.IngestStatsVO;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 高并发流量上报异步削峰管道服务（R6 / R14 / R16）：
 * 1. LinkedBlockingQueue(5000) + Semaphore(5000) 整批原子准入，背压过载立即返回 429 且零部分入队；
 * 2. 60s 本地卡口元数据缓存，支持卡口 CRUD 联动失效；
 * 3. 严格单写者消费线程（ingestConsumerExecutor core=1, max=1）+ ReentrantLock flushLock 串行刷盘，
 *    覆盖定时（500ms）、满批（200 条）、syncFlush=true 与 @PreDestroy 优雅排空；
 * 4. 刷盘前按 (stationId, recordTime) 去重（保留最新）并升序排序防 InnoDB 死锁，异常自动逐条降级并统计 failedCount。
 */
@Service
public class TrafficIngestService {
    private static final Logger log = LoggerFactory.getLogger(TrafficIngestService.class);

    public static final int DEFAULT_QUEUE_CAPACITY = 5000;
    public static final int DEFAULT_FLUSH_BATCH_SIZE = 200;
    public static final long DEFAULT_FLUSH_INTERVAL_MS = 500L;
    public static final int MAX_REQUEST_BATCH_SIZE = 500;
    public static final long STATION_CACHE_TTL_MS = 60_000L;

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final TrafficRecordMapper trafficRecordMapper;
    private final RoadStationMapper roadStationMapper;
    private final CacheAndLockService cacheAndLockService;
    private final Executor ingestConsumerExecutor;
    private final int queueCapacity;
    private final int flushBatchSize;
    private final long flushIntervalMs;

    private final LinkedBlockingQueue<TrafficRecord> queue;
    private final Semaphore permits;
    private final ReentrantLock flushLock = new ReentrantLock();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicInteger inFlightCount = new AtomicInteger(0);
    private volatile boolean shuttingDown = false;

    private final Object stationCacheLock = new Object();
    private volatile Map<String, RoadStation> stationCacheByCode = Collections.emptyMap();
    private volatile Map<Long, RoadStation> stationCacheById = Collections.emptyMap();
    private volatile long stationCacheLoadedAtMs = 0L;

    private final AtomicLong acceptedCount = new AtomicLong(0L);
    private final AtomicLong flushedCount = new AtomicLong(0L);
    private final AtomicLong deduplicatedCount = new AtomicLong(0L);
    private final AtomicLong failedCount = new AtomicLong(0L);
    private final AtomicLong rejectedCount = new AtomicLong(0L);
    private final AtomicLong batchFlushes = new AtomicLong(0L);

    private final ScheduledExecutorService flushTicker;

    @Autowired
    public TrafficIngestService(TrafficRecordMapper trafficRecordMapper,
                                RoadStationMapper roadStationMapper,
                                CacheAndLockService cacheAndLockService,
                                @Qualifier(ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR)
                                ThreadPoolTaskExecutor ingestConsumerExecutor) {
        this(trafficRecordMapper, roadStationMapper, cacheAndLockService, ingestConsumerExecutor,
                DEFAULT_QUEUE_CAPACITY, DEFAULT_FLUSH_BATCH_SIZE, DEFAULT_FLUSH_INTERVAL_MS, true);
    }

    TrafficIngestService(TrafficRecordMapper trafficRecordMapper,
                         RoadStationMapper roadStationMapper,
                         CacheAndLockService cacheAndLockService,
                         Executor ingestConsumerExecutor,
                         int queueCapacity,
                         int flushBatchSize,
                         long flushIntervalMs,
                         boolean startTicker) {
        this.trafficRecordMapper = trafficRecordMapper;
        this.roadStationMapper = roadStationMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.ingestConsumerExecutor = ingestConsumerExecutor;
        this.queueCapacity = Math.max(1, queueCapacity);
        this.flushBatchSize = Math.max(1, flushBatchSize);
        this.flushIntervalMs = Math.max(50L, flushIntervalMs);
        this.queue = new LinkedBlockingQueue<>(this.queueCapacity);
        this.permits = new Semaphore(this.queueCapacity);

        if (startTicker) {
            this.flushTicker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "utfp-ingest-ticker");
                t.setDaemon(true);
                return t;
            });
            this.flushTicker.scheduleWithFixedDelay(
                    this::onScheduledTick,
                    this.flushIntervalMs,
                    this.flushIntervalMs,
                    TimeUnit.MILLISECONDS);
        } else {
            this.flushTicker = null;
        }
    }

    /**
     * 批量接收交通流上报记录。先校验并解析卡口与字段，再通过 Semaphore 整批原子准入。
     */
    public IngestResult ingestBatch(List<IngestRecordItem> items, boolean syncFlush) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("上报记录列表不能为空");
        }
        if (items.size() > MAX_REQUEST_BATCH_SIZE) {
            throw new IllegalArgumentException("单次批量上报最多支持 " + MAX_REQUEST_BATCH_SIZE + " 条记录");
        }

        List<TrafficRecord> prepared = prepareRecords(items);
        int batchSize = prepared.size();

        // R6: 整批原子准入，许可不足立即 429，不发生部分入队
        if (!permits.tryAcquire(batchSize)) {
            rejectedCount.addAndGet(batchSize);
            throw new TooManyRequestsException(
                    "流量上报队列背压过载，请稍后重试（当前队列水位: " + getPendingSize() + "/" + queueCapacity + "）",
                    2L);
        }

        int enqueued = 0;
        try {
            for (TrafficRecord rec : prepared) {
                if (!queue.offer(rec)) {
                    throw new TooManyRequestsException("流量上报队列已满，请稍后重试", 2L);
                }
                enqueued++;
            }
        } catch (RuntimeException ex) {
            int unused = batchSize - enqueued;
            if (unused > 0) {
                permits.release(unused);
            }
            throw ex;
        }

        acceptedCount.addAndGet(batchSize);

        int flushedNow = 0;
        if (syncFlush) {
            flushedNow = drainAndFlush();
        } else if (queue.size() >= flushBatchSize) {
            scheduleFlushAsync();
        }

        return new IngestResult(batchSize, flushedNow, syncFlush, getPendingSize(), queueCapacity);
    }

    /**
     * 卡口新增/修改/删除时主动失效本地 60s 卡口缓存（R6）。
     */
    public void invalidateStationCache() {
        synchronized (stationCacheLock) {
            stationCacheLoadedAtMs = 0L;
            stationCacheByCode = Collections.emptyMap();
            stationCacheById = Collections.emptyMap();
        }
    }

    /**
     * 严格串行排空当前队列并批量落库（R14: ReentrantLock flushLock 串行化所有触发源）。
     */
    public int drainAndFlush() {
        flushLock.lock();
        try {
            int totalFlushed = 0;
            while (!queue.isEmpty()) {
                List<TrafficRecord> batch = new ArrayList<>(flushBatchSize);
                int drained = queue.drainTo(batch, flushBatchSize);
                if (drained <= 0) {
                    break;
                }
                inFlightCount.addAndGet(drained);
                try {
                    totalFlushed += persistBatch(batch);
                } finally {
                    // R6: 出队数据落盘结束后再释放许可与在途计数，确保 queueSize==0 严格等价于全部落盘完成
                    inFlightCount.addAndGet(-drained);
                    permits.release(drained);
                }
            }
            if (totalFlushed > 0) {
                evictDashboardCache();
            }
            return totalFlushed;
        } finally {
            flushLock.unlock();
        }
    }

    public int getPendingQueueSize() {
        return getPendingSize();
    }

    public long getAcceptedTotal() {
        return acceptedCount.get();
    }

    public long getFlushedTotal() {
        return flushedCount.get();
    }

    public long getRejectedTotal() {
        return rejectedCount.get();
    }

    /**
     * 返回强类型实时上报管道统计视图（匹配 /api/v1/ingest/stats 与压测脚本口径）。
     */
    public IngestStatsVO getStatsVO() {
        int queued = queue.size();
        int inFlight = inFlightCount.get();
        long flushed = flushedCount.get();
        return new IngestStatsVO(
                queued + inFlight,
                queued,
                inFlight,
                queueCapacity,
                permits.availablePermits(),
                acceptedCount.get(),
                flushed,
                flushed,
                deduplicatedCount.get(),
                failedCount.get(),
                rejectedCount.get(),
                batchFlushes.get(),
                flushBatchSize,
                flushIntervalMs,
                stationCacheByCode.size()
        );
    }

    /**
     * 返回实时上报管道统计指标（匹配 benchmark_concurrency.py 与运维观测口径）。
     */
    public Map<String, Object> getStats() {
        IngestStatsVO vo = getStatsVO();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("queueSize", vo.queueSize());
        stats.put("queuedCount", vo.queuedCount());
        stats.put("inFlightCount", vo.inFlightCount());
        stats.put("queueCapacity", vo.queueCapacity());
        stats.put("availablePermits", vo.availablePermits());
        stats.put("acceptedCount", vo.acceptedCount());
        stats.put("flushedCount", vo.flushedCount());
        stats.put("persistedCount", vo.persistedCount());
        stats.put("deduplicatedCount", vo.deduplicatedCount());
        stats.put("failedCount", vo.failedCount());
        stats.put("rejectedCount", vo.rejectedCount());
        stats.put("batchFlushes", vo.batchFlushes());
        stats.put("flushBatchSize", vo.flushBatchSize());
        stats.put("flushIntervalMs", vo.flushIntervalMs());
        stats.put("stationCacheSize", vo.stationCacheSize());
        return stats;
    }

    @PreDestroy
    public void shutdown() {
        shuttingDown = true;
        if (flushTicker != null) {
            flushTicker.shutdownNow();
        }
        try {
            int drained = drainAndFlush();
            if (drained > 0) {
                log.info("TrafficIngestService 优雅停机排空完成，最终落库 {} 条记录", drained);
            }
        } catch (Exception ex) {
            log.warn("TrafficIngestService 优雅停机排空异常: {}", ex.getMessage());
        }
    }

    private void onScheduledTick() {
        if (shuttingDown || queue.isEmpty()) {
            return;
        }
        scheduleFlushAsync();
    }

    private void scheduleFlushAsync() {
        if (shuttingDown || !flushScheduled.compareAndSet(false, true)) {
            return;
        }
        Runnable task = () -> {
            try {
                drainAndFlush();
            } catch (Exception ex) {
                log.warn("异步刷盘消费任务执行异常: {}", ex.getMessage());
            } finally {
                flushScheduled.set(false);
                if (!shuttingDown && !queue.isEmpty()) {
                    scheduleFlushAsync();
                }
            }
        };
        if (ingestConsumerExecutor != null) {
            ingestConsumerExecutor.execute(task);
        } else {
            task.run();
        }
    }

    private int persistBatch(List<TrafficRecord> rawBatch) {
        if (rawBatch == null || rawBatch.isEmpty()) {
            return 0;
        }

        // R6: 按 (stationId, recordTime) 去重（保留最新）并升序排序，消除并发 Upsert InnoDB 死锁
        TreeMap<RecordKey, TrafficRecord> ordered = new TreeMap<>();
        for (TrafficRecord rec : rawBatch) {
            if (rec == null || rec.getStationId() == null || rec.getRecordTime() == null) {
                failedCount.incrementAndGet();
                continue;
            }
            ordered.put(new RecordKey(rec.getStationId(), rec.getRecordTime()), rec);
        }

        int validInput = rawBatch.size();
        int deduped = Math.max(0, validInput - ordered.size());
        if (deduped > 0) {
            deduplicatedCount.addAndGet(deduped);
        }

        List<TrafficRecord> sortedBatch = new ArrayList<>(ordered.values());
        if (sortedBatch.isEmpty()) {
            return 0;
        }

        try {
            trafficRecordMapper.upsertBatch(sortedBatch);
            flushedCount.addAndGet(sortedBatch.size());
            batchFlushes.incrementAndGet();
            return sortedBatch.size();
        } catch (Exception batchEx) {
            log.warn("批量 upsertBatch 失败（size={}），降级逐条写入: {}", sortedBatch.size(), batchEx.getMessage());
            int persisted = 0;
            for (TrafficRecord rec : sortedBatch) {
                try {
                    trafficRecordMapper.upsertBatch(Collections.singletonList(rec));
                    flushedCount.incrementAndGet();
                    persisted++;
                } catch (Exception singleEx) {
                    failedCount.incrementAndGet();
                    log.warn("逐条降级写入失败 (stationId={}, recordTime={}): {}",
                            rec.getStationId(), rec.getRecordTime(), singleEx.getMessage());
                }
            }
            if (persisted > 0) {
                batchFlushes.incrementAndGet();
            }
            return persisted;
        }
    }

    private List<TrafficRecord> prepareRecords(List<IngestRecordItem> items) {
        ensureStationCacheFresh(false);
        boolean refreshedForMiss = false;
        List<TrafficRecord> prepared = new ArrayList<>(items.size());

        for (int i = 0; i < items.size(); i++) {
            IngestRecordItem item = items.get(i);
            if (item == null) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条上报记录不能为空");
            }
            RoadStation station = resolveStation(item);
            if (station == null && !refreshedForMiss) {
                ensureStationCacheFresh(true);
                refreshedForMiss = true;
                station = resolveStation(item);
            }
            if (station == null) {
                String ref = item.getStationCode() != null ? item.getStationCode() : String.valueOf(item.getStationId());
                throw new IllegalArgumentException("第 " + (i + 1) + " 条上报记录包含未知卡口: " + ref);
            }

            LocalDateTime recordTime = parseRecordTime(item.getRecordTime(), i + 1);
            if (item.getFlowCount() == null || item.getFlowCount() < 0) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条上报记录 flowCount 必须为非负整数");
            }
            if (item.getAvgSpeed() == null || item.getAvgSpeed().compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条上报记录 avgSpeed 必须为非负数");
            }
            BigDecimal occ = item.getOccupancy() != null ? item.getOccupancy() : BigDecimal.ZERO;
            if (occ.compareTo(BigDecimal.ZERO) < 0 || occ.compareTo(HUNDRED) > 0) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条上报记录 occupancy 必须在 0~100 之间");
            }

            int flowThreshold = station.getFlowThreshold() != null ? station.getFlowThreshold() : 1200;
            BigDecimal speedThreshold = station.getSpeedThreshold() != null
                    ? station.getSpeedThreshold()
                    : BigDecimal.valueOf(25.0);
            int level = StationController.evaluateCongestionLevel(
                    item.getFlowCount(), item.getAvgSpeed(), flowThreshold, speedThreshold);

            TrafficRecord rec = new TrafficRecord();
            rec.setStationId(station.getId());
            rec.setRecordTime(recordTime);
            rec.setFlowCount(item.getFlowCount());
            rec.setAvgSpeed(item.getAvgSpeed());
            rec.setOccupancy(occ);
            rec.setCongestionLevel(level);
            prepared.add(rec);
        }
        return prepared;
    }

    private RoadStation resolveStation(IngestRecordItem item) {
        if (item.getStationCode() != null && !item.getStationCode().isBlank()) {
            return stationCacheByCode.get(item.getStationCode().trim());
        }
        if (item.getStationId() != null) {
            return stationCacheById.get(item.getStationId());
        }
        return null;
    }

    private void ensureStationCacheFresh(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && stationCacheLoadedAtMs > 0L && (now - stationCacheLoadedAtMs) < STATION_CACHE_TTL_MS) {
            return;
        }
        synchronized (stationCacheLock) {
            long lockedNow = System.currentTimeMillis();
            if (!forceRefresh && stationCacheLoadedAtMs > 0L && (lockedNow - stationCacheLoadedAtMs) < STATION_CACHE_TTL_MS) {
                return;
            }
            List<RoadStation> stations = roadStationMapper.selectList(null);
            Map<String, RoadStation> byCode = new HashMap<>();
            Map<Long, RoadStation> byId = new HashMap<>();
            if (stations != null) {
                for (RoadStation s : stations) {
                    if (s == null) {
                        continue;
                    }
                    if (s.getStationCode() != null && !s.getStationCode().isBlank()) {
                        byCode.put(s.getStationCode().trim(), s);
                    }
                    if (s.getId() != null) {
                        byId.put(s.getId(), s);
                    }
                }
            }
            stationCacheByCode = Collections.unmodifiableMap(byCode);
            stationCacheById = Collections.unmodifiableMap(byId);
            stationCacheLoadedAtMs = System.currentTimeMillis();
        }
    }

    private LocalDateTime parseRecordTime(String raw, int rowNo) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("第 " + rowNo + " 条上报记录 recordTime 不能为空");
        }
        String trimmed = raw.trim();
        try {
            return LocalDateTime.parse(trimmed, DT_FMT);
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDateTime.parse(trimmed);
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("第 " + rowNo + " 条上报记录 recordTime 格式错误（需 yyyy-MM-dd HH:mm:ss）");
            }
        }
    }

    private void evictDashboardCache() {
        if (cacheAndLockService != null) {
            cacheAndLockService.evictCache(
                    DashboardController.CACHE_KEY_SUMMARY,
                    DashboardController.CACHE_KEY_MAP_STATIONS,
                    DashboardController.CACHE_KEY_DISTRICT_RANKING);
        }
    }

    private int getPendingSize() {
        return queue.size() + inFlightCount.get();
    }

    private record RecordKey(Long stationId, LocalDateTime recordTime) implements Comparable<RecordKey> {
        @Override
        public int compareTo(RecordKey other) {
            int cmp = Long.compare(this.stationId, other.stationId);
            if (cmp != 0) {
                return cmp;
            }
            return this.recordTime.compareTo(other.recordTime);
        }
    }

    public record IngestResult(int accepted, int flushed, boolean syncFlush, int queueSize, int queueCapacity) {}

    public static class IngestRecordItem {
        private Long stationId;
        private String stationCode;
        private String recordTime;
        private Integer flowCount;
        private BigDecimal avgSpeed;
        private BigDecimal occupancy;

        public Long getStationId() { return stationId; }
        public void setStationId(Long stationId) { this.stationId = stationId; }
        public String getStationCode() { return stationCode; }
        public void setStationCode(String stationCode) { this.stationCode = stationCode; }
        public String getRecordTime() { return recordTime; }
        public void setRecordTime(String recordTime) { this.recordTime = recordTime; }
        public Integer getFlowCount() { return flowCount; }
        public void setFlowCount(Integer flowCount) { this.flowCount = flowCount; }
        public BigDecimal getAvgSpeed() { return avgSpeed; }
        public void setAvgSpeed(BigDecimal avgSpeed) { this.avgSpeed = avgSpeed; }
        public BigDecimal getOccupancy() { return occupancy; }
        public void setOccupancy(BigDecimal occupancy) { this.occupancy = occupancy; }
    }
}
