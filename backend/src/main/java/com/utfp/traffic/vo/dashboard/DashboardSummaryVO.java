package com.utfp.traffic.vo.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 大屏核心 KPI 汇总视图。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DashboardSummaryVO(
        long totalFlow,
        double avgSpeed,
        int totalStations,
        int congestedStations,
        int slowStations,
        long pendingAlerts,
        String cacheMode
) {
}
