package com.utfp.traffic.controller;

import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.config.ThreadPoolConfig;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

@Tag(name = "7. 系统中间件与可观测性监控", description = "实时查看 Redis/Caffeine 缓存模式、缓存命中率、受管线程池水位、Spring AI 引擎、Resilience4j 熔断/限流与 WebSocket 事件流状态")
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

    public SystemStatusController(CacheAndLockService cacheAndLockService,
                                  AlertEventBus alertEventBus,
                                  DeepSeekClient deepSeekClient,
                                  CircuitBreakerRegistry circuitBreakerRegistry,
                                  RateLimiterRegistry rateLimiterRegistry) {
        this(cacheAndLockService, alertEventBus, deepSeekClient, circuitBreakerRegistry, rateLimiterRegistry,
                null, null, null, null);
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
                                  ThreadPoolTaskExecutor alertEventExecutor) {
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.deepSeekClient = deepSeekClient;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.rateLimiterRegistry = rateLimiterRegistry;
        this.aiSseExecutor = aiSseExecutor;
        this.ingestConsumerExecutor = ingestConsumerExecutor;
        this.asyncAuditExecutor = asyncAuditExecutor;
        this.alertEventExecutor = alertEventExecutor;
    }

    @GetMapping("/middleware-status")
    public ApiResponse<Map<String, Object>> middlewareStatus() {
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
        return ApiResponse.ok(data);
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
}
