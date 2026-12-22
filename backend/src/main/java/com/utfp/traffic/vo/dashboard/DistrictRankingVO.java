package com.utfp.traffic.vo.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 行政区拥堵排名视图。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DistrictRankingVO(
        String district,
        int stationCount,
        int congestedCount,
        int slowCount,
        int avgFlow,
        double avgSpeed,
        double loadRatio,
        double congestionIndex
) {
}
