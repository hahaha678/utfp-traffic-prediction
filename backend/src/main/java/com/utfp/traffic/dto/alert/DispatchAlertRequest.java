package com.utfp.traffic.dto.alert;

import jakarta.validation.constraints.NotNull;

public record DispatchAlertRequest(
        @NotNull Long stationId,
        Long predictionId,
        Integer peakFlow,
        String peakTime,
        String modelName,
        String message,
        Boolean forceCreate
) {}
