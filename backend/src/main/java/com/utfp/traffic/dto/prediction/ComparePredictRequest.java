package com.utfp.traffic.dto.prediction;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 三模型（ST_GRU / MLP_NN / EWMA）对比预测请求 DTO。
 */
public record ComparePredictRequest(
        @NotNull Long stationId,
        @Min(1) @Max(24) int horizonSteps,
        Boolean autoAlert
) {
    public static ComparePredictRequest from(Long stationId, int horizonSteps, Boolean autoAlert) {
        return new ComparePredictRequest(stationId, horizonSteps, autoAlert);
    }

    public boolean shouldAutoAlert() {
        return Boolean.TRUE.equals(autoAlert);
    }
}
