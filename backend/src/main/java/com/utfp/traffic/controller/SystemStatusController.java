package com.utfp.traffic.controller;

import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.SlowRequestTracker;
import com.utfp.traffic.infra.TraceIdFilter;
import com.utfp.traffic.service.TrafficIngestService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Tag(name = "7. 系统中间件与可观测性监控", description = "实时查看 Redis/Caffeine 缓存模式、缓存命中率、受管线程池水位、Spring AI 引擎、Resilience4j 熔断/限流、JVM/HTTP 指标与慢请求追踪状态")
@RestController
@RequestMapping("/api/v1/system")
public class SystemStatusController {
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final DeepSeekClient deepSeekClient;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final RateLimiterRegistry rateLimiterRegistry;
    private final ThreadPoolTaskExecutor aiSseExecutor;
    private final ThreadPoolTaskExecutor ingestConsumerExecutor;
    private final ThreadPoolTaskExecutor asyncAuditExecutor;
    private final ThreadPoolTaskExecutor alertEventExecutor;
    private final TrafficIngestService trafficIngestService;
    private final SlowRequestTracker slowRequestTracker;
    private final MeterRegistry meterRegistry;
    private final long slowRequestThresholdMs;

    public SystemStatusController(CacheAndLockService cacheAndLockService,
                                  AlertEventBus alertEventBus,
                                  DeepSeekClient deepSeekClient,
                                  CircuitBreakerRegistry circuitBreakerRegistry,
                                  RateLimiterRegistry rateLimiterRegistry) {
        this(cacheAndLockService, alertEventBus, deepSeekClient, circuitBreakerRegistry, rateLimiterRegistry,
                null, null, null, null, null, null, null, 500L);
    }

    public SystemStatusController(CacheAndLockService cacheAndLockService,
                                  AlertEventBus alertEventBus,
                                  DeepSeekClient deepSeekClient,
                                  CircuitBreakerRegistry circuitBreakerRegistry,
                                  RateLimiterRegistry rateLimiterRegistry,
                                  ThreadPoolTaskExecutor aiSseExecutor,
                                  ThreadPoolTaskExecutor ingestConsumerExecutor,
                                  ThreadPoolTaskExecutor asyncAuditExecutor,
                                  ThreadPoolTaskExecutor alertEventExecutor) {
        this(cacheAndLockService, alertEventBus, deepSeekClient, circuitBreakerRegistry, rateLimiterRegistry,
                aiSseExecutor, ingestConsumerExecutor, asyncAuditExecutor, alertEventExecutor,
                null, null, null, 500L);
    }

    @Autowired
    public SystemStatusController(CacheAndLockService cacheAndLockService,
                                  AlertEventBus alertEventBus,
                                  DeepSeekClient deepSeekClient,
                                  CircuitBreakerRegistry circuitBreakerRegistry,
                                  RateLimiterRegistry rateLimiterRegistry,
                                  @Qualifier(ThreadPoolConfig.AI_SSE_EXECUTOR)
                                  ThreadPoolTaskExecutor aiSseExecutor,
                                  @Qualifier(ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR)
                                  ThreadPoolTaskExecutor ingestConsumerExecutor,
                                  @Qualifier(ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR)
                                  ThreadPoolTaskExecutor asyncAuditExecutor,
                                  @Qualifier(ThreadPoolConfig.ALERT_EVENT_EXECUTOR)
                                  ThreadPoolTaskExecutor alertEventExecutor,
                                  TrafficIngestService trafficIngestService,
                                  SlowRequestTracker slowRequestTracker,
                                  MeterRegistry meterRegistry,
                                  @Value("${utfp.observability.slow-request-ms:500}") long slowRequestThresholdMs) {
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.deepSeekClient = deepSeekClient;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.rateLimiterRegistry = rateLimiterRegistry;
        this.aiSseExecutor = aiSseExecutor;
        this.ingestConsumerExecutor = ingestConsumerExecutor;
        this.asyncAuditExecutor = asyncAuditExecutor;
        this.alertEventExecutor = alertEventExecutor;
        this.trafficIngestService = trafficIngestService;
        this.slowRequestTracker = slowRequestTracker;
        this.meterRegistry = meterRegistry;
        this.slowRequestThresholdMs = Math.max(1L, slowRequestThresholdMs);
    }

    @Operation(summary = "获取系统中间件与线程池运行状态")
    @GetMapping("/middleware-status")
    public ApiResponse<Map<String, Object>> middlewareStatus() {
        return ApiResponse.ok(buildMiddlewareSnapshot());
    }

    @Operation(summary = "获取系统运行态可观测性聚合指标（面向已登录用户脱敏返回）")
    @GetMapping("/observability")
    public ApiResponse<Map<String, Object>> observability() {
        String currentTraceId = MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("traceId", currentTraceId != null ? currentTraceId : "");
        data.put("timestamp", OffsetDateTime.now().toString());
        data.put("jvm", buildJvmSnapshot());
        data.put("http", buildHttpSnapshot());
        data.put("middleware", buildMiddlewareSnapshot());
        data.put("ingest", buildIngestSnapshot());
        data.put("slowRequests", slowRequestTracker != null
                ? slowRequestTracker.getRecentSlowRequests()
                : Collections.emptyList());
        return ApiResponse.ok(data);
    }

    private Map<String, Object> buildJvmSnapshot() {
        MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = memoryMXBean.getHeapMemoryUsage();
        long heapUsedBytes = Math.max(0L, heap.getUsed());
        long heapMaxBytes = heap.getMax() > 0L ? heap.getMax() : Math.max(heap.getCommitted(), heapUsedBytes);
        double heapUsedMb = round2(heapUsedBytes / (1024.0 * 1024.0));
        double heapMaxMb = round2(heapMaxBytes / (1024.0 * 1024.0));
        double heapUsagePercent = heapMaxBytes > 0L ? round2((heapUsedBytes * 100.0) / heapMaxBytes) : 0.0;

        MemoryUsage nonHeap = memoryMXBean.getNonHeapMemoryUsage();
        double nonHeapUsedMb = round2(Math.max(0L, nonHeap.getUsed()) / (1024.0 * 1024.0));

        RuntimeMXBean runtimeMXBean = ManagementFactory.getRuntimeMXBean();
        long uptimeSeconds = Math.max(0L, runtimeMXBean.getUptime() / 1000L);
        int availableProcessors = Runtime.getRuntime().availableProcessors();

        double systemCpuLoadPercent = readCpuPercent(true);
        double processCpuLoadPercent = readCpuPercent(false);

        long gcCount = 0L;
        long gcTimeMs = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = gc.getCollectionCount();
            if (count > 0L) {
                gcCount += count;
            }
            long time = gc.getCollectionTime();
            if (time > 0L) {
                gcTimeMs += time;
            }
        }

        Map<String, Object> jvm = new LinkedHashMap<>();
        jvm.put("heapUsedMb", heapUsedMb);
        jvm.put("heapMaxMb", heapMaxMb);
        jvm.put("heapUsagePercent", heapUsagePercent);
        jvm.put("nonHeapUsedMb", nonHeapUsedMb);
        jvm.put("uptimeSeconds", uptimeSeconds);
        jvm.put("availableProcessors", availableProcessors);
        jvm.put("systemCpuLoadPercent", systemCpuLoadPercent);
        jvm.put("processCpuLoadPercent", processCpuLoadPercent);
        jvm.put("gcCount", gcCount);
        jvm.put("gcTimeMs", gcTimeMs);
        return jvm;
    }

    private double readCpuPercent(boolean system) {
        OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            double load = system ? sunOs.getCpuLoad() : sunOs.getProcessCpuLoad();
            if (Double.isFinite(load) && load >= 0.0) {
                return round2(load * 100.0);
            }
        }
        if (meterRegistry != null) {
            Gauge gauge = meterRegistry.find(system ? "system.cpu.usage" : "process.cpu.usage").gauge();
            if (gauge != null) {
                double value = gauge.value();
                if (Double.isFinite(value) && value >= 0.0) {
                    return round2(value * 100.0);
                }
            }
        }
        return 0.0;
    }

    private Map<String, Object> buildHttpSnapshot() {
        long totalRequests = 0L;
        double totalTimeMs = 0.0;
        double maxLatencyMs = 0.0;

        if (meterRegistry != null) {
            Collection<Timer> timers = meterRegistry.find("http.server.requests").timers();
            for (Timer timer : timers) {
                totalRequests += timer.count();
                double timerTotalMs = timer.totalTime(TimeUnit.MILLISECONDS);
                if (Double.isFinite(timerTotalMs) && timerTotalMs > 0.0) {
                    totalTimeMs += timerTotalMs;
                }
                double timerMaxMs = timer.max(TimeUnit.MILLISECONDS);
                if (Double.isFinite(timerMaxMs) && timerMaxMs > maxLatencyMs) {
                    maxLatencyMs = timerMaxMs;
                }
            }
        }

        double avgLatencyMs = totalRequests > 0L ? round2(totalTimeMs / totalRequests) : 0.0;
        long slowRequestTotal = slowRequestTracker != null ? slowRequestTracker.getSlowRequestTotalCount() : 0L;

        Map<String, Object> http = new LinkedHashMap<>();
        http.put("totalRequests", totalRequests);
        http.put("avgLatencyMs", avgLatencyMs);
        http.put("maxLatencyMs", round2(maxLatencyMs));
        http.put("slowRequestThresholdMs", slowRequestThresholdMs);
        http.put("slowRequestTotal", slowRequestTotal);
        return http;
    }

    private Map<String, Object> buildMiddlewareSnapshot() {
        var pyCb = circuitBreakerRegistry.circuitBreaker("pythonPredict");
        var aiCb = circuitBreakerRegistry.circuitBreaker("deepseekAi");
        var aiRl = rateLimiterRegistry.rateLimiter("deepseekAi");

        Map<String, Object> cbs = new LinkedHashMap<>();
        cbs.put("pythonPredict", pyCb.getState().name());
        cbs.put("deepseekAi", aiCb.getState().name());

        Map<String, Object> threadPools = new LinkedHashMap<>();
        putPoolMetrics(threadPools, ThreadPoolConfig.AI_SSE_EXECUTOR, aiSseExecutor);
        putPoolMetrics(threadPools, ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR, ingestConsumerExecutor);
        putPoolMetrics(threadPools, ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR, asyncAuditExecutor);
        putPoolMetrics(threadPools, ThreadPoolConfig.ALERT_EVENT_EXECUTOR, alertEventExecutor);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("aiEngine", deepSeekClient.getEngineModeLabel());
        data.put("aiConfigured", deepSeekClient.isConfigured());
        data.put("cacheMode", cacheAndLockService.getCacheMode());
        data.put("redisOnline", cacheAndLockService.isRedisAvailable());
        data.put("eventBusMode", alertEventBus.getTransportMode());
        data.put("eventsPublished", alertEventBus.getPublishedCount());
        data.put("circuitBreakers", cbs);
        data.put("deepseekRateLimitAvailable", aiRl.getMetrics().getAvailablePermissions());
        data.put("cacheMetrics", cacheAndLockService.getMetricsSnapshot());
        data.put("threadPools", threadPools);
        return data;
    }

    private Map<String, Object> buildIngestSnapshot() {
        Map<String, Object> ingest = new LinkedHashMap<>();
        if (trafficIngestService == null) {
            ingest.put("queueSize", 0);
            ingest.put("queueCapacity", TrafficIngestService.DEFAULT_QUEUE_CAPACITY);
            ingest.put("availablePermits", TrafficIngestService.DEFAULT_QUEUE_CAPACITY);
            ingest.put("acceptedCount", 0L);
            ingest.put("flushedCount", 0L);
            ingest.put("deduplicatedCount", 0L);
            ingest.put("failedCount", 0L);
            ingest.put("rejectedCount", 0L);
            ingest.put("batchFlushes", 0L);
            return ingest;
        }
        Map<String, Object> stats = trafficIngestService.getStats();
        ingest.put("queueSize", stats.getOrDefault("queueSize", 0));
        ingest.put("queueCapacity", stats.getOrDefault("queueCapacity", TrafficIngestService.DEFAULT_QUEUE_CAPACITY));
        ingest.put("availablePermits", stats.getOrDefault("availablePermits", 0));
        ingest.put("acceptedCount", stats.getOrDefault("acceptedCount", 0L));
        ingest.put("flushedCount", stats.getOrDefault("flushedCount", 0L));
        ingest.put("deduplicatedCount", stats.getOrDefault("deduplicatedCount", 0L));
        ingest.put("failedCount", stats.getOrDefault("failedCount", 0L));
        ingest.put("rejectedCount", stats.getOrDefault("rejectedCount", 0L));
        ingest.put("batchFlushes", stats.getOrDefault("batchFlushes", 0L));
        return ingest;
    }

    private void putPoolMetrics(Map<String, Object> container, String name, ThreadPoolTaskExecutor executor) {
        if (executor == null) {
            return;
        }
        ThreadPoolExecutor tpe = executor.getThreadPoolExecutor();
        int active = executor.getActiveCount();
        int poolSize = executor.getPoolSize();
        int corePoolSize = executor.getCorePoolSize();
        int maxPoolSize = executor.getMaxPoolSize();
        int queueSize = tpe.getQueue().size();
        int configuredCapacity = executor.getQueueCapacity();
        int queueCapacity = configuredCapacity > 0
                ? configuredCapacity
                : queueSize + tpe.getQueue().remainingCapacity();

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("active", active);
        metrics.put("activeCount", active);
        metrics.put("poolSize", poolSize);
        metrics.put("corePoolSize", corePoolSize);
        metrics.put("maxPoolSize", maxPoolSize);
        metrics.put("queueSize", queueSize);
        metrics.put("queueCapacity", queueCapacity);
        metrics.put("completedTaskCount", tpe.getCompletedTaskCount());
        container.put(name, metrics);
    }

    private static double round2(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return Math.round(value * 100.0) / 100.0;
    }
}
