package com.utfp.traffic.vo.prediction;

import com.utfp.traffic.entity.RoadStation;

import java.util.Collections;
import java.util.List;

/**
 * 三模型对比预测接口（POST /api/v1/predictions/compare）强类型响应 VO。
 */
public record ComparePredictVO(
        Long taskId,
        Long stationId,
        String stationName,
        String modelName,
        int threshold,
        List<PredictPointVO> recentHistory,
        ModelOutputVO stGru,
        String stGruModelUsed,
        boolean dlModelReady,
        ModelOutputVO mlpNn,
        ModelOutputVO ewma,
        int peakFlow,
        String peakTime,
        boolean alertTriggered,
        Long alertId,
        boolean duplicateDetected,
        Long existingAlertId,
        String existingAlertTime,
        boolean fallback
) {
    public ComparePredictVO {
        recentHistory = recentHistory == null ? Collections.emptyList() : List.copyOf(recentHistory);
    }

    public static ComparePredictVO from(Long taskId,
                                        RoadStation station,
                                        String modelName,
                                        int threshold,
                                        List<PredictPointVO> recentHistory,
                                        ModelOutputVO stGru,
                                        String stGruModelUsed,
                                        boolean dlModelReady,
                                        ModelOutputVO mlpNn,
                                        ModelOutputVO ewma,
                                        int peakFlow,
                                        String peakTime,
                                        boolean alertTriggered,
                                        Long alertId,
                                        boolean duplicateDetected,
                                        Long existingAlertId,
                                        String existingAlertTime,
                                        boolean fallback) {
        return new ComparePredictVO(
                taskId,
                station.getId(),
                station.getStationName(),
                modelName,
                threshold,
                recentHistory,
                stGru,
                stGruModelUsed,
                dlModelReady,
                mlpNn,
                ewma,
                peakFlow,
                peakTime,
                alertTriggered,
                alertId,
                duplicateDetected,
                existingAlertId,
                existingAlertTime,
                fallback
        );
    }
}
