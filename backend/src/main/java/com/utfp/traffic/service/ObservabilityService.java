package com.utfp.traffic.service;

import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.SlowRequestTracker;
import com.utfp.traffic.infra.TraceIdFilter;
import com.utfp.traffic.vo.system.CacheMetricsVO;
import com.utfp.traffic.vo.system.CircuitBreakerStatusVO;
import com.utfp.traffic.vo.system.HttpMetricsVO;
import com.utfp.traffic.vo.system.IngestMetricsVO;
import com.utfp.traffic.vo.system.JvmMetricsVO;
import com.utfp.traffic.vo.system.MiddlewareStatusVO;
import com.utfp.traffic.vo.system.ObservabilityVO;
import com.utfp.traffic.vo.system.ThreadPoolMetricsVO;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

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
import java.util.concurrent.TimeUnit;

/**
 * 系统中间件探测与运行态可观测性指标聚合服务。
 */
@Service
public class ObservabilityService {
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

    public ObservabilityService(CacheAndLockService cacheAndLockService,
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

    public MiddlewareStatusVO getMiddlewareStatus() {
        var pyCb = circuitBreakerRegistry.circuitBreaker("pythonPredict");
        var aiCb = circuitBreakerRegistry.circuitBreaker("deepseekAi");
        var aiRl = rateLimiterRegistry.rateLimiter("deepseekAi");

        CircuitBreakerStatusVO circuitBreakers = new CircuitBreakerStatusVO(
                pyCb.getState().name(),
                aiCb.getState().name()
        );

        Map<String, ThreadPoolMetricsVO> threadPools = new LinkedHashMap<>();
        putPoolMetrics(threadPools, ThreadPoolConfig.AI_SSE_EXECUTOR, aiSseExecutor);
        putPoolMetrics(threadPools, ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR, ingestConsumerExecutor);
        putPoolMetrics(threadPools, ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR, asyncAuditExecutor);
        putPoolMetrics(threadPools, ThreadPoolConfig.ALERT_EVENT_EXECUTOR, alertEventExecutor);

        return new MiddlewareStatusVO(
                deepSeekClient.getEngineModeLabel(),
                deepSeekClient.isConfigured(),
                cacheAndLockService.getCacheMode(),
                cacheAndLockService.isRedisAvailable(),
                alertEventBus.getTransportMode(),
                alertEventBus.getPublishedCount(),
                circuitBreakers,
                aiRl.getMetrics().getAvailablePermissions(),
                CacheMetricsVO.from(cacheAndLockService.getMetricsSnapshot()),
                threadPools
        );
    }

    public ObservabilityVO getObservabilitySnapshot() {
        String currentTraceId = MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY);
        return new ObservabilityVO(
                currentTraceId != null ? currentTraceId : "",
                OffsetDateTime.now().toString(),
                buildJvmSnapshot(),
                buildHttpSnapshot(),
                getMiddlewareStatus(),
                buildIngestSnapshot(),
                slowRequestTracker != null
                        ? slowRequestTracker.getRecentSlowRequests()
                        : Collections.emptyList()
        );
    }

    private JvmMetricsVO buildJvmSnapshot() {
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

        return new JvmMetricsVO(
                heapUsedMb,
                heapMaxMb,
                heapUsagePercent,
                nonHeapUsedMb,
                uptimeSeconds,
                availableProcessors,
                systemCpuLoadPercent,
                processCpuLoadPercent,
                gcCount,
                gcTimeMs
        );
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

    private HttpMetricsVO buildHttpSnapshot() {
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

        return new HttpMetricsVO(
                totalRequests,
                avgLatencyMs,
                round2(maxLatencyMs),
                slowRequestThresholdMs,
                slowRequestTotal
        );
    }

    private IngestMetricsVO buildIngestSnapshot() {
        if (trafficIngestService == null) {
            return IngestMetricsVO.empty();
        }
        return IngestMetricsVO.from(trafficIngestService.getStats());
    }

    private void putPoolMetrics(Map<String, ThreadPoolMetricsVO> container,
                                String name,
                                ThreadPoolTaskExecutor executor) {
        if (executor == null) {
            return;
        }
        container.put(name, ThreadPoolMetricsVO.from(executor));
    }

    private static double round2(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return Math.round(value * 100.0) / 100.0;
    }
}
