package com.utfp.traffic.controller;

import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@Tag(name = "7. 系统中间件与可观测性监控", description = "实时查看 Redis/Caffeine 缓存模式、Spring AI 引擎、Resilience4j 熔断/限流与 WebSocket 事件流状态")
@RestController
@RequestMapping("/api/v1/system")
public class SystemStatusController {
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final DeepSeekClient deepSeekClient;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final RateLimiterRegistry rateLimiterRegistry;

    public SystemStatusController(CacheAndLockService cacheAndLockService,
                                  AlertEventBus alertEventBus,
                                  DeepSeekClient deepSeekClient,
                                  CircuitBreakerRegistry circuitBreakerRegistry,
                                  RateLimiterRegistry rateLimiterRegistry) {
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.deepSeekClient = deepSeekClient;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.rateLimiterRegistry = rateLimiterRegistry;
    }

    @GetMapping("/middleware-status")
    public ApiResponse<Map<String, Object>> middlewareStatus() {
        var pyCb = circuitBreakerRegistry.circuitBreaker("pythonPredict");
        var aiCb = circuitBreakerRegistry.circuitBreaker("deepseekAi");
        var aiRl = rateLimiterRegistry.rateLimiter("deepseekAi");

        Map<String, Object> cbs = new LinkedHashMap<>();
        cbs.put("pythonPredict", pyCb.getState().name());
        cbs.put("deepseekAi", aiCb.getState().name());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("aiEngine", deepSeekClient.getEngineModeLabel());
        data.put("aiConfigured", deepSeekClient.isConfigured());
        data.put("cacheMode", cacheAndLockService.getCacheMode());
        data.put("redisOnline", cacheAndLockService.isRedisAvailable());
        data.put("eventBusMode", alertEventBus.getTransportMode());
        data.put("eventsPublished", alertEventBus.getPublishedCount());
        data.put("circuitBreakers", cbs);
        data.put("deepseekRateLimitAvailable", aiRl.getMetrics().getAvailablePermissions());
        return ApiResponse.ok(data);
    }
}
