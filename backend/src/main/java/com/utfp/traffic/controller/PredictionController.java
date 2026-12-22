package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.dto.prediction.ComparePredictRequest;
import com.utfp.traffic.dto.prediction.RunPredictRequest;
import com.utfp.traffic.entity.PredictionTask;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.PredictionService;
import com.utfp.traffic.vo.prediction.ComparePredictVO;
import com.utfp.traffic.vo.prediction.RunPredictVO;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "4. 短时交通流量预测与评估", description = "单模型/三模型时空对比预测与历史评估记录")
@RestController
@RequestMapping("/api/v1/predictions")
public class PredictionController {

    private final PredictionService predictionService;

    public PredictionController(PredictionService predictionService) {
        this.predictionService = predictionService;
    }

    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 20, windowSeconds = 60, key = "predictions:run")
    @PostMapping("/run")
    public ApiResponse<RunPredictVO> run(@Valid @RequestBody RunPredictRequest req, Authentication auth) {
        return predictionService.run(req, resolveUserId(auth));
    }

    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 20, windowSeconds = 60, key = "predictions:compare")
    @PostMapping("/compare")
    public ApiResponse<ComparePredictVO> compare(@Valid @RequestBody ComparePredictRequest req, Authentication auth) {
        return predictionService.compare(req, resolveUserId(auth));
    }

    @GetMapping("/history")
    public ApiResponse<List<PredictionTask>> history(@RequestParam(required = false) Long stationId) {
        return ApiResponse.ok(predictionService.history(stationId));
    }

    /** 兼容既有反射测试的旧请求类型重载（非 HTTP 映射入口） */
    @Deprecated
    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 20, windowSeconds = 60, key = "predictions:run")
    public ApiResponse<RunPredictVO> run(RunPredictReq req, Authentication auth) {
        return run(RunPredictRequest.from(req.stationId(), req.modelName(), req.horizonSteps(), req.autoAlert()), auth);
    }

    /** 兼容既有反射测试的旧请求类型重载（非 HTTP 映射入口） */
    @Deprecated
    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 20, windowSeconds = 60, key = "predictions:compare")
    public ApiResponse<ComparePredictVO> compare(ComparePredictReq req, Authentication auth) {
        return compare(ComparePredictRequest.from(req.stationId(), req.horizonSteps(), req.autoAlert()), auth);
    }

    private Long resolveUserId(Authentication auth) {
        JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        return user.userId();
    }

    @Deprecated
    public record RunPredictReq(
            @NotNull Long stationId,
            String modelName,
            @Min(1) @Max(24) int horizonSteps,
            Boolean autoAlert
    ) {}

    @Deprecated
    public record ComparePredictReq(
            @NotNull Long stationId,
            @Min(1) @Max(24) int horizonSteps,
            Boolean autoAlert
    ) {}
}
