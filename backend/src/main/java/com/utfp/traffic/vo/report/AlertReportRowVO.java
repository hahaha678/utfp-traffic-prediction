package com.utfp.traffic.vo.report;

import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysUser;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 拥堵预警工单报表导出行 VO。
 */
public record AlertReportRowVO(
        Long id,
        String stationName,
        String district,
        String alertTypeLabel,
        String severityLabel,
        String message,
        String statusLabel,
        String handlerName,
        String handleNote,
        String createdAt,
        String handledAt
) {
    public static AlertReportRowVO from(CongestionAlert alert,
                                        RoadStation station,
                                        SysUser handler,
                                        DateTimeFormatter formatter) {
        String resolvedHandler = "";
        if (handler != null) {
            if (handler.getRealName() != null && !handler.getRealName().isBlank()) {
                resolvedHandler = handler.getRealName();
            } else if (handler.getUsername() != null) {
                resolvedHandler = handler.getUsername();
            }
        }
        return new AlertReportRowVO(
                alert.getId(),
                station != null && station.getStationName() != null ? station.getStationName() : "未知卡口",
                station != null && station.getDistrict() != null ? station.getDistrict() : "",
                "PREDICTED".equals(alert.getAlertType()) ? "预测前瞻" : "实时拥堵",
                formatSeverity(alert.getSeverity()),
                alert.getMessage(),
                Integer.valueOf(1).equals(alert.getStatus()) ? "已处理" : "待处理",
                resolvedHandler,
                alert.getHandleNote(),
                formatTime(alert.getCreatedAt(), formatter),
                formatTime(alert.getHandledAt(), formatter)
        );
    }

    private static String formatSeverity(Integer severity) {
        return Integer.valueOf(2).equals(severity) ? "严重" : "一般";
    }

    private static String formatTime(LocalDateTime time, DateTimeFormatter formatter) {
        return time == null ? "" : time.format(formatter);
    }
}
