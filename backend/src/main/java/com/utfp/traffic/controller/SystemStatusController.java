package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.service.ObservabilityService;
import com.utfp.traffic.vo.system.MiddlewareStatusVO;
import com.utfp.traffic.vo.system.ObservabilityVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "7. 系统中间件与可观测性监控", description = "实时查看 Redis/Caffeine 缓存模式、缓存命中率、受管线程池水位、Spring AI 引擎、Resilience4j 熔断/限流、JVM/HTTP 指标与慢请求追踪状态")
@RestController
@RequestMapping("/api/v1/system")
public class SystemStatusController {
    private final ObservabilityService observabilityService;

    public SystemStatusController(ObservabilityService observabilityService) {
        this.observabilityService = observabilityService;
    }

    @Operation(summary = "获取系统中间件与线程池运行状态")
    @GetMapping("/middleware-status")
    public ApiResponse<MiddlewareStatusVO> middlewareStatus() {
        return ApiResponse.ok(observabilityService.getMiddlewareStatus());
    }

    @Operation(summary = "获取系统运行态可观测性聚合指标（面向已登录用户脱敏返回）")
    @GetMapping("/observability")
    public ApiResponse<ObservabilityVO> observability() {
        return ApiResponse.ok(observabilityService.getObservabilitySnapshot());
    }
}
