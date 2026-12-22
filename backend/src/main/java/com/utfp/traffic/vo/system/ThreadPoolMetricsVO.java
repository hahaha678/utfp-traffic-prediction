package com.utfp.traffic.vo.system;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 受管线程池水位指标视图。
 */
public record ThreadPoolMetricsVO(
        int active,
        int activeCount,
        int poolSize,
        int corePoolSize,
        int maxPoolSize,
        int queueSize,
        int queueCapacity,
        long completedTaskCount
) {
    public static ThreadPoolMetricsVO from(ThreadPoolTaskExecutor executor) {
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
        return new ThreadPoolMetricsVO(
                active,
                active,
                poolSize,
                corePoolSize,
                maxPoolSize,
                queueSize,
                queueCapacity,
                tpe.getCompletedTaskCount()
        );
    }
}
