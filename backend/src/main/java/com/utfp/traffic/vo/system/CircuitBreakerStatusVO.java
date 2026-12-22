package com.utfp.traffic.vo.system;

/**
 * Resilience4j 熔断器状态视图。
 */
public record CircuitBreakerStatusVO(
        String pythonPredict,
        String deepseekAi
) {
}
