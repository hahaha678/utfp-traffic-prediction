package com.utfp.traffic.vo.system;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 系统中间件与受管线程池运行状态视图。
 */
public record MiddlewareStatusVO(
        String aiEngine,
        boolean aiConfigured,
        String cacheMode,
        boolean redisOnline,
        String eventBusMode,
        long eventsPublished,
        CircuitBreakerStatusVO circuitBreakers,
        int deepseekRateLimitAvailable,
        CacheMetricsVO cacheMetrics,
        Map<String, ThreadPoolMetricsVO> threadPools
) {
    public MiddlewareStatusVO {
        threadPools = threadPools == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(threadPools));
    }
}
