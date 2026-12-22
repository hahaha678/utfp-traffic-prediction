package com.utfp.traffic.dto.prediction;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 单模型短时交通流量预测请求 DTO。
 */
public record RunPredictRequest(
        @NotNull Long stationId,
        String modelName,
        @Min(1) @Max(24) int horizonSteps,
        Boolean autoAlert
) {
    public static RunPredictRequest from(Long stationId, String modelName, int horizonSteps, Boolean autoAlert) {
        return new RunPredictRequest(stationId, modelName, horizonSteps, autoAlert);
    }

    public String resolvedModelName() {
        return (modelName == null || modelName.isBlank()) ? "MLP_NN" : modelName;
    }

    public boolean shouldAutoAlert() {
        return Boolean.TRUE.equals(autoAlert);
    }
}
