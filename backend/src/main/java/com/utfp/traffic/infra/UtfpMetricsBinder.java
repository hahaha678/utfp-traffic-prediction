package com.utfp.traffic.infra;

import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.service.TrafficIngestService;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * UTFP 业务指标 Micrometer / Prometheus 绑定器。
 * 严格遵循 S9：所有 Gauge 与 FunctionCounter 均直接强绑定到长生命周期单例 Bean，
 * 严禁绑定 getMetricsSnapshot() 等临时 Map，避免 GC 后 WeakReference 被回收导致指标永久变为 NaN。
 */
@Component
public class UtfpMetricsBinder implements MeterBinder {
    private final CacheAndLockService cacheAndLockService;
    private final TrafficIngestService trafficIngestService;
    private final SlowRequestTracker slowRequestTracker;
    private final ThreadPoolTaskExecutor aiSseExecutor;
    private final ThreadPoolTaskExecutor ingestConsumerExecutor;
    private final ThreadPoolTaskExecutor asyncAuditExecutor;
    private final ThreadPoolTaskExecutor alertEventExecutor;

    public UtfpMetricsBinder(
            CacheAndLockService cacheAndLockService,
            TrafficIngestService trafficIngestService,
            SlowRequestTracker slowRequestTracker,
            @Qualifier(ThreadPoolConfig.AI_SSE_EXECUTOR) ThreadPoolTaskExecutor aiSseExecutor,
            @Qualifier(ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR) ThreadPoolTaskExecutor ingestConsumerExecutor,
            @Qualifier(ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR) ThreadPoolTaskExecutor asyncAuditExecutor,
            @Qualifier(ThreadPoolConfig.ALERT_EVENT_EXECUTOR) ThreadPoolTaskExecutor alertEventExecutor) {
        this.cacheAndLockService = cacheAndLockService;
        this.trafficIngestService = trafficIngestService;
        this.slowRequestTracker = slowRequestTracker;
        this.aiSseExecutor = aiSseExecutor;
        this.ingestConsumerExecutor = ingestConsumerExecutor;
        this.asyncAuditExecutor = asyncAuditExecutor;
        this.alertEventExecutor = alertEventExecutor;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        if (registry == null) {
            return;
        }

        if (cacheAndLockService != null) {
            Gauge.builder("utfp.cache.hit.rate", cacheAndLockService, CacheAndLockService::getHitRatePercent)
                    .description("UTFP cache hit rate percentage (0-100)")
                    .register(registry);
            FunctionCounter.builder("utfp.cache.hits", cacheAndLockService, CacheAndLockService::getHitCount)
                    .description("Total UTFP cache hits")
                    .register(registry);
            FunctionCounter.builder("utfp.cache.misses", cacheAndLockService, CacheAndLockService::getMissCount)
                    .description("Total UTFP cache misses")
                    .register(registry);
            FunctionCounter.builder(
                            "utfp.cache.singleflight.coalesced",
                            cacheAndLockService,
                            CacheAndLockService::getSingleFlightCoalescedCount)
                    .description("Total UTFP SingleFlight coalesced cache loads")
                    .register(registry);
        }

        if (trafficIngestService != null) {
            Gauge.builder("utfp.ingest.queue.size", trafficIngestService, TrafficIngestService::getPendingQueueSize)
                    .description("Current pending record count in UTFP ingest pipeline")
                    .register(registry);
            FunctionCounter.builder("utfp.ingest.accepted", trafficIngestService, TrafficIngestService::getAcceptedTotal)
                    .description("Total accepted traffic ingest records")
                    .register(registry);
            FunctionCounter.builder("utfp.ingest.flushed", trafficIngestService, TrafficIngestService::getFlushedTotal)
                    .description("Total flushed traffic ingest records")
                    .register(registry);
            FunctionCounter.builder("utfp.ingest.rejected", trafficIngestService, TrafficIngestService::getRejectedTotal)
                    .description("Total backpressure-rejected traffic ingest records")
                    .register(registry);
        }

        registerThreadPoolMetrics(registry, ThreadPoolConfig.AI_SSE_EXECUTOR, aiSseExecutor);
        registerThreadPoolMetrics(registry, ThreadPoolConfig.INGEST_CONSUMER_EXECUTOR, ingestConsumerExecutor);
        registerThreadPoolMetrics(registry, ThreadPoolConfig.ASYNC_AUDIT_EXECUTOR, asyncAuditExecutor);
        registerThreadPoolMetrics(registry, ThreadPoolConfig.ALERT_EVENT_EXECUTOR, alertEventExecutor);

        if (slowRequestTracker != null) {
            FunctionCounter.builder("utfp.slow.requests", slowRequestTracker, SlowRequestTracker::getSlowRequestTotalCount)
                    .description("Total slow HTTP requests tracked by UTFP")
                    .register(registry);
        }
    }

    private void registerThreadPoolMetrics(MeterRegistry registry, String poolName, ThreadPoolTaskExecutor executor) {
        if (executor == null) {
            return;
        }
        Gauge.builder("utfp.threadpool.active", executor, ThreadPoolTaskExecutor::getActiveCount)
                .description("Current active thread count in managed UTFP thread pool")
                .tag("pool", poolName)
                .register(registry);
        Gauge.builder("utfp.threadpool.max", executor, ThreadPoolTaskExecutor::getMaxPoolSize)
                .description("Configured maximum pool size in managed UTFP thread pool")
                .tag("pool", poolName)
                .register(registry);
        Gauge.builder("utfp.threadpool.queue.size", executor, UtfpMetricsBinder::getPoolQueueSize)
                .description("Current queued task count in managed UTFP thread pool")
                .tag("pool", poolName)
                .register(registry);
        Gauge.builder("utfp.threadpool.queue.capacity", executor, UtfpMetricsBinder::getPoolQueueCapacity)
                .description("Configured queue capacity in managed UTFP thread pool")
                .tag("pool", poolName)
                .register(registry);
    }

    private static double getPoolQueueSize(ThreadPoolTaskExecutor executor) {
        ThreadPoolExecutor tpe = executor.getThreadPoolExecutor();
        return tpe.getQueue().size();
    }

    private static double getPoolQueueCapacity(ThreadPoolTaskExecutor executor) {
        int configured = executor.getQueueCapacity();
        if (configured > 0) {
            return configured;
        }
        ThreadPoolExecutor tpe = executor.getThreadPoolExecutor();
        return (double) tpe.getQueue().size() + tpe.getQueue().remainingCapacity();
    }
}
