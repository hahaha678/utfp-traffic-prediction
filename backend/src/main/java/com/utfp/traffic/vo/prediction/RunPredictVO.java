package com.utfp.traffic.vo.prediction;

import com.utfp.traffic.entity.RoadStation;

import java.util.Collections;
import java.util.List;

/**
 * 单模型短时预测接口（POST /api/v1/predictions/run）强类型响应 VO。
 */
public record RunPredictVO(
        Long taskId,
        Long stationId,
        String stationName,
        String modelName,
        boolean fallback,
        int threshold,
        List<PredictPointVO> recentHistory,
        List<PredictPointVO> predictedSeries,
        int peakFlow,
        String peakTime,
        MetricsVO metrics,
        boolean alertTriggered,
        Long alertId,
        boolean duplicateDetected,
        Long existingAlertId,
        String existingAlertTime
) {
    public RunPredictVO {
        recentHistory = recentHistory == null ? Collections.emptyList() : List.copyOf(recentHistory);
        predictedSeries = predictedSeries == null ? Collections.emptyList() : List.copyOf(predictedSeries);
    }

    public static RunPredictVO from(Long taskId,
                                    RoadStation station,
                                    String modelName,
                                    boolean fallback,
                                    int threshold,
                                    List<PredictPointVO> recentHistory,
                                    List<PredictPointVO> predictedSeries,
                                    int peakFlow,
                                    String peakTime,
                                    MetricsVO metrics,
                                    boolean alertTriggered,
                                    Long alertId,
                                    boolean duplicateDetected,
                                    Long existingAlertId,
                                    String existingAlertTime) {
        return new RunPredictVO(
                taskId,
                station.getId(),
                station.getStationName(),
                modelName,
                fallback,
                threshold,
                recentHistory,
                predictedSeries,
                peakFlow,
                peakTime,
                metrics,
                alertTriggered,
                alertId,
                duplicateDetected,
                existingAlertId,
                existingAlertTime
        );
    }
}
