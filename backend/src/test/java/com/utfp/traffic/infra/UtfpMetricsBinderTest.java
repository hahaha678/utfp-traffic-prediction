package com.utfp.traffic.infra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.controller.SystemStatusController;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.service.ObservabilityService;
import com.utfp.traffic.service.TrafficIngestService;
import com.utfp.traffic.vo.system.HttpMetricsVO;
import com.utfp.traffic.vo.system.IngestMetricsVO;
import com.utfp.traffic.vo.system.JvmMetricsVO;
import com.utfp.traffic.vo.system.MiddlewareStatusVO;
import com.utfp.traffic.vo.system.ObservabilityVO;
import com.utfp.traffic.vo.system.ThreadPoolMetricsVO;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class UtfpMetricsBinderTest {

    private CacheAndLockService cacheAndLockService;
    private TrafficIngestService trafficIngestService;
    private SlowRequestTracker slowRequestTracker;
    private ThreadPoolTaskExecutor aiSseExecutor;
    private ThreadPoolTaskExecutor ingestConsumerExecutor;
    private ThreadPoolTaskExecutor asyncAuditExecutor;
    private ThreadPoolTaskExecutor alertEventExecutor;
    private UtfpMetricsBinder binder;

    @BeforeEach
    void setUp() {
        ObjectProvider<StringRedisTemplate> emptyRedisProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        cacheAndLockService = new CacheAndLockService(emptyRedisProvider, false);

        RoadStation station = new RoadStation();
        station.setId(1L);
        station.setStationCode("JN-001");
        station.setStationName("经十路历山路口");
        station.setFlowThreshold(1200);
        station.setSpeedThreshold(BigDecimal.valueOf(25.0));

        RoadStationMapper stationMapper = (RoadStationMapper) Proxy.newProxyInstance(
                RoadStationMapper.class.getClassLoader(),
                new Class<?>[]{RoadStationMapper.class},
                (proxy, method, args) -> {
                    if ("selectList".equals(method.getName())) {
                        return List.of(station);
                    }
                    return defaultPrimitiveReturn(method.getReturnType());
                });

        TrafficRecordMapper recordMapper = (TrafficRecordMapper) Proxy.newProxyInstance(
                TrafficRecordMapper.class.getClassLoader(),
                new Class<?>[]{TrafficRecordMapper.class},
                (proxy, method, args) -> {
                    if ("upsertBatch".equals(method.getName()) || "upsertBatchInternal".equals(method.getName())) {
                        return args != null && args.length > 0 && args[0] instanceof List<?> list ? list.size() : 0;
                    }
                    return defaultPrimitiveReturn(method.getReturnType());
                });

        ThreadPoolConfig poolConfig = new ThreadPoolConfig();
        aiSseExecutor = poolConfig.aiSseExecutor();
        ingestConsumerExecutor = poolConfig.ingestConsumerExecutor();
        asyncAuditExecutor = poolConfig.asyncAuditExecutor();
        alertEventExecutor = poolConfig.alertEventExecutor();

        trafficIngestService = new TrafficIngestService(
                recordMapper, stationMapper, cacheAndLockService, ingestConsumerExecutor);
        slowRequestTracker = new SlowRequestTracker();
        binder = new UtfpMetricsBinder(
                cacheAndLockService,
                trafficIngestService,
                slowRequestTracker,
                aiSseExecutor,
                ingestConsumerExecutor,
                asyncAuditExecutor,
                alertEventExecutor);
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
        if (trafficIngestService != null) {
            trafficIngestService.shutdown();
        }
        if (aiSseExecutor != null) {
            aiSseExecutor.shutdown();
        }
        if (ingestConsumerExecutor != null) {
            ingestConsumerExecutor.shutdown();
        }
        if (asyncAuditExecutor != null) {
            asyncAuditExecutor.shutdown();
        }
        if (alertEventExecutor != null) {
            alertEventExecutor.shutdown();
        }
    }

    @Test
    void prometheusAndSimpleMetricsRemainFiniteNonNaNAfterGcAndMatchExactNames() throws Exception {
        PrometheusMeterRegistry prometheusRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        SimpleMeterRegistry simpleRegistry = new SimpleMeterRegistry();
        binder.bindTo(prometheusRegistry);
        binder.bindTo(simpleRegistry);

        // 产生真实缓存命中/未命中、上报刷盘、慢请求样本
        assertEquals("v1", cacheAndLockService.getOrLoad("obs:k1", Duration.ofSeconds(30), () -> "v1"));
        assertEquals("v1", cacheAndLockService.getOrLoad("obs:k1", Duration.ofSeconds(30), () -> "v2"));
        assertEquals("v1", cacheAndLockService.getOrLoad("obs:k1", Duration.ofSeconds(30), () -> "v3"));

        TrafficIngestService.IngestRecordItem item = new TrafficIngestService.IngestRecordItem();
        item.setStationCode("JN-001");
        item.setRecordTime("2026-12-22 09:00:00");
        item.setFlowCount(680);
        item.setAvgSpeed(BigDecimal.valueOf(36.5));
        item.setOccupancy(BigDecimal.valueOf(22.0));
        TrafficIngestService.IngestResult ingestResult = trafficIngestService.ingestBatch(List.of(item), true);
        assertEquals(1, ingestResult.accepted());
        assertEquals(1, ingestResult.flushed());

        slowRequestTracker.record("abcd1234ef567890", "GET", "/api/v1/dashboard/summary?token=secret", 200, 612L);

        // S9 强引用防 WeakReference NaN 回归校验：显式多次 GC
        for (int i = 0; i < 3; i++) {
            byte[] garbage = new byte[1024 * 256];
            assertNotNull(garbage);
            System.gc();
            Thread.sleep(20);
        }

        // 验证 SimpleMeterRegistry 中所有指标均为有限非 NaN 且与轻量 Getter 一致
        Gauge hitRateGauge = simpleRegistry.find("utfp.cache.hit.rate").gauge();
        assertNotNull(hitRateGauge);
        assertTrue(Double.isFinite(hitRateGauge.value()));
        assertEquals(cacheAndLockService.getHitRatePercent(), hitRateGauge.value(), 0.01);

        FunctionCounter hitsCounter = simpleRegistry.find("utfp.cache.hits").functionCounter();
        FunctionCounter missesCounter = simpleRegistry.find("utfp.cache.misses").functionCounter();
        FunctionCounter coalescedCounter = simpleRegistry.find("utfp.cache.singleflight.coalesced").functionCounter();
        assertNotNull(hitsCounter);
        assertNotNull(missesCounter);
        assertNotNull(coalescedCounter);
        assertEquals(2.0, hitsCounter.count());
        assertEquals(1.0, missesCounter.count());
        assertEquals(1L, cacheAndLockService.getDbLoadCount());
        assertEquals(0.0, coalescedCounter.count());

        Gauge queueSizeGauge = simpleRegistry.find("utfp.ingest.queue.size").gauge();
        FunctionCounter acceptedCounter = simpleRegistry.find("utfp.ingest.accepted").functionCounter();
        FunctionCounter flushedCounter = simpleRegistry.find("utfp.ingest.flushed").functionCounter();
        FunctionCounter rejectedCounter = simpleRegistry.find("utfp.ingest.rejected").functionCounter();
        assertNotNull(queueSizeGauge);
        assertNotNull(acceptedCounter);
        assertNotNull(flushedCounter);
        assertNotNull(rejectedCounter);
        assertEquals(0.0, queueSizeGauge.value());
        assertEquals(1.0, acceptedCounter.count());
        assertEquals(1.0, flushedCounter.count());
        assertEquals(0.0, rejectedCounter.count());

        FunctionCounter slowCounter = simpleRegistry.find("utfp.slow.requests").functionCounter();
        assertNotNull(slowCounter);
        assertEquals(1.0, slowCounter.count());

        List<String> poolNames = List.of(
                ThreadPoolConfig.AI_SSE_EXECUTOR,
                ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR,
                ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR,
                ThreadPoolConfig.ALERT_EVENT_EXECUTOR
        );
        for (String poolName : poolNames) {
            Gauge active = simpleRegistry.find("utfp.threadpool.active").tag("pool", poolName).gauge();
            Gauge max = simpleRegistry.find("utfp.threadpool.max").tag("pool", poolName).gauge();
            Gauge qSize = simpleRegistry.find("utfp.threadpool.queue.size").tag("pool", poolName).gauge();
            Gauge qCap = simpleRegistry.find("utfp.threadpool.queue.capacity").tag("pool", poolName).gauge();
            assertNotNull(active, "missing active gauge for " + poolName);
            assertNotNull(max, "missing max gauge for " + poolName);
            assertNotNull(qSize, "missing queue size gauge for " + poolName);
            assertNotNull(qCap, "missing queue capacity gauge for " + poolName);
            assertTrue(Double.isFinite(active.value()) && active.value() >= 0.0);
            assertTrue(Double.isFinite(max.value()) && max.value() >= 1.0);
            assertTrue(Double.isFinite(qSize.value()) && qSize.value() >= 0.0);
            assertTrue(Double.isFinite(qCap.value()) && qCap.value() >= 1.0);
        }

        // 验证 Prometheus scrape 输出包含全部 13 个精确指标名且无 _total_total、无 NaN
        String scrape = prometheusRegistry.scrape();
        assertFalse(scrape.contains("_total_total"), "Prometheus output must not contain _total_total:\n" + scrape);
        assertFalse(scrape.contains("NaN"), "Prometheus output must not contain NaN:\n" + scrape);

        List<String> expectedPrometheusMetrics = List.of(
                "utfp_cache_hit_rate",
                "utfp_cache_hits_total",
                "utfp_cache_misses_total",
                "utfp_cache_singleflight_coalesced_total",
                "utfp_ingest_queue_size",
                "utfp_ingest_accepted_total",
                "utfp_ingest_flushed_total",
                "utfp_ingest_rejected_total",
                "utfp_threadpool_active",
                "utfp_threadpool_max",
                "utfp_threadpool_queue_size",
                "utfp_threadpool_queue_capacity",
                "utfp_slow_requests_total"
        );
        for (String metricName : expectedPrometheusMetrics) {
            assertTrue(scrape.contains(metricName), "Missing Prometheus metric " + metricName + " in:\n" + scrape);
        }
        for (String poolName : poolNames) {
            assertTrue(scrape.contains("pool=\"" + poolName + "\""), "Missing pool tag " + poolName);
        }
    }

    @Test
    void systemObservabilityEndpointMatchesSharedContract() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        Timer fastTimer = Timer.builder("http.server.requests")
                .tag("uri", "/api/v1/dashboard/summary")
                .register(meterRegistry);
        fastTimer.record(10, TimeUnit.MILLISECONDS);
        Timer slowerTimer = Timer.builder("http.server.requests")
                .tag("uri", "/api/v1/stations")
                .register(meterRegistry);
        slowerTimer.record(30, TimeUnit.MILLISECONDS);

        slowRequestTracker.record("1122334455667788", "GET", "/api/v1/dashboard/summary?secret=1", 200, 612L);

        AlertEventBus alertEventBus = new AlertEventBus(cacheAndLockService, null, alertEventExecutor);
        DeepSeekClient deepSeekClient = new DeepSeekClient("", "https://api.deepseek.com", "deepseek-chat", null);
        CircuitBreakerRegistry cbRegistry = CircuitBreakerRegistry.ofDefaults();
        RateLimiterRegistry rlRegistry = RateLimiterRegistry.ofDefaults();

        ObservabilityService observabilityService = new ObservabilityService(
                cacheAndLockService,
                alertEventBus,
                deepSeekClient,
                cbRegistry,
                rlRegistry,
                aiSseExecutor,
                ingestConsumerExecutor,
                asyncAuditExecutor,
                alertEventExecutor,
                trafficIngestService,
                slowRequestTracker,
                meterRegistry,
                500L
        );
        SystemStatusController controller = new SystemStatusController(observabilityService);

        MDC.put(TraceIdFilter.MDC_TRACE_ID_KEY, "a1b2c3d4e5f60718");
        ApiResponse<ObservabilityVO> response = controller.observability();

        assertEquals(200, response.getCode());
        assertEquals("a1b2c3d4e5f60718", response.getTraceId());

        ObservabilityVO data = response.getData();
        assertNotNull(data);
        assertEquals("a1b2c3d4e5f60718", data.traceId());
        assertNotNull(data.timestamp());

        // 1. jvm
        JvmMetricsVO jvm = data.jvm();
        assertNotNull(jvm);
        assertTrue(jvm.heapUsedMb() > 0.0);
        assertTrue(jvm.heapMaxMb() > 0.0);
        assertTrue(jvm.heapUsagePercent() >= 0.0);
        assertTrue(jvm.nonHeapUsedMb() >= 0.0);
        assertTrue(jvm.uptimeSeconds() >= 0L);
        assertTrue(jvm.availableProcessors() >= 1);
        assertTrue(jvm.systemCpuLoadPercent() >= 0.0);
        assertTrue(jvm.processCpuLoadPercent() >= 0.0);
        assertTrue(jvm.gcCount() >= 0L);
        assertTrue(jvm.gcTimeMs() >= 0L);

        // 2. http
        HttpMetricsVO http = data.http();
        assertNotNull(http);
        assertEquals(2L, http.totalRequests());
        assertEquals(20.0, http.avgLatencyMs(), 0.01);
        assertEquals(30.0, http.maxLatencyMs(), 0.01);
        assertEquals(500L, http.slowRequestThresholdMs());
        assertEquals(1L, http.slowRequestTotal());

        // 3. middleware + threadPools
        MiddlewareStatusVO middleware = data.middleware();
        assertNotNull(middleware);
        assertNotNull(middleware.aiEngine());
        assertFalse(middleware.aiConfigured());
        assertEquals("CAFFEINE_FALLBACK", middleware.cacheMode());
        assertFalse(middleware.redisOnline());
        assertEquals("LOCAL_ASYNC + WEBSOCKET", middleware.eventBusMode());
        assertEquals(0L, middleware.eventsPublished());
        assertNotNull(middleware.circuitBreakers());
        assertEquals("CLOSED", middleware.circuitBreakers().pythonPredict());
        assertEquals("CLOSED", middleware.circuitBreakers().deepseekAi());
        assertTrue(middleware.deepseekRateLimitAvailable() >= 0);
        assertNotNull(middleware.cacheMetrics());

        Map<String, ThreadPoolMetricsVO> threadPools = middleware.threadPools();
        assertNotNull(threadPools);
        assertEquals(4, threadPools.size());
        ThreadPoolMetricsVO aiPool = threadPools.get(ThreadPoolConfig.AI_SSE_EXECUTOR);
        assertNotNull(aiPool);
        assertEquals(0, aiPool.active());
        assertEquals(0, aiPool.activeCount());
        assertEquals(4, aiPool.corePoolSize());
        assertEquals(12, aiPool.maxPoolSize());
        assertEquals(32, aiPool.queueCapacity());
        assertTrue(aiPool.poolSize() >= 0);
        assertTrue(aiPool.queueSize() >= 0);
        assertTrue(aiPool.completedTaskCount() >= 0L);

        // 4. ingest
        IngestMetricsVO ingest = data.ingest();
        assertNotNull(ingest);
        assertEquals(0, ingest.queueSize());
        assertEquals(5000, ingest.queueCapacity());
        assertEquals(5000, ingest.availablePermits());
        assertEquals(0L, ingest.acceptedCount());
        assertEquals(0L, ingest.flushedCount());
        assertEquals(0L, ingest.deduplicatedCount());
        assertEquals(0L, ingest.failedCount());
        assertEquals(0L, ingest.rejectedCount());
        assertEquals(0L, ingest.batchFlushes());

        // 5. slowRequests (S11 确认无 queryString)
        List<SlowRequestTracker.SlowRequestRecord> slowRequests = data.slowRequests();
        assertNotNull(slowRequests);
        assertEquals(1, slowRequests.size());
        assertEquals("1122334455667788", slowRequests.get(0).traceId());
        assertEquals("GET", slowRequests.get(0).method());
        assertEquals("/api/v1/dashboard/summary", slowRequests.get(0).uri());
        assertEquals(200, slowRequests.get(0).status());
        assertEquals(612L, slowRequests.get(0).elapsedMs());
        assertNotNull(slowRequests.get(0).timestamp());

        // 6. 验证 JSON 字段契约与前端 SystemMonitorDrawer.vue 100% 兼容
        JsonNode root = new ObjectMapper().valueToTree(data);
        assertEquals("a1b2c3d4e5f60718", root.path("traceId").asText());
        assertTrue(root.path("jvm").has("heapUsedMb"));
        assertTrue(root.path("jvm").has("heapUsagePercent"));
        assertTrue(root.path("http").has("slowRequestThresholdMs"));
        assertEquals("CLOSED", root.path("middleware").path("circuitBreakers").path("pythonPredict").asText());
        assertTrue(root.path("middleware").path("cacheMetrics").has("singleFlightCoalesced"));
        assertEquals(32, root.path("middleware").path("threadPools")
                .path(ThreadPoolConfig.AI_SSE_EXECUTOR).path("queueCapacity").asInt());
        assertEquals(5000, root.path("ingest").path("queueCapacity").asInt());

        // 7. 验证可选依赖为空时仍可安全降级返回默认快照
        ObservabilityService minimalService = new ObservabilityService(
                cacheAndLockService, alertEventBus, deepSeekClient, cbRegistry, rlRegistry,
                null, null, null, null, null, null, null, 500L);
        SystemStatusController minimalController = new SystemStatusController(minimalService);
        ApiResponse<ObservabilityVO> minimalResp = minimalController.observability();
        assertEquals(200, minimalResp.getCode());
        assertNotNull(minimalResp.getData().ingest());
        assertEquals(5000, minimalResp.getData().ingest().queueCapacity());
        assertTrue(minimalResp.getData().middleware().threadPools().isEmpty());
        assertTrue(minimalResp.getData().slowRequests().isEmpty());
    }

    private static Object defaultPrimitiveReturn(Class<?> returnType) {
        if (!returnType.isPrimitive()) {
            return null;
        }
        if (returnType == boolean.class) return false;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == short.class) return (short) 0;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0f;
        if (returnType == double.class) return 0d;
        if (returnType == char.class) return '\0';
        return null;
    }
}
