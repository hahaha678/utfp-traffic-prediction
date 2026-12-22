package com.utfp.traffic.vo.report;

import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 历史流量报表导出行 VO。
 */
public record TrafficReportRowVO(
        String stationCode,
        String stationName,
        String district,
        String recordTime,
        Integer flowCount,
        BigDecimal avgSpeed,
        BigDecimal occupancy,
        String congestionLevelLabel
) {
    public static TrafficReportRowVO from(TrafficRecord record,
                                          RoadStation station,
                                          DateTimeFormatter formatter) {
        LocalDateTime time = record != null ? record.getRecordTime() : null;
        return new TrafficReportRowVO(
                station != null && station.getStationCode() != null ? station.getStationCode() : "",
                station != null && station.getStationName() != null ? station.getStationName() : "",
                station != null && station.getDistrict() != null ? station.getDistrict() : "",
                time != null ? time.format(formatter) : "",
                record != null ? record.getFlowCount() : null,
                record != null ? record.getAvgSpeed() : null,
                record != null ? record.getOccupancy() : null,
                formatCongestionLevel(record != null ? record.getCongestionLevel() : null)
        );
    }

    public static String formatCongestionLevel(Integer level) {
        if (level == null) {
            return "畅通";
        }
        return switch (level) {
            case 2 -> "拥堵";
            case 1 -> "缓行";
            default -> "畅通";
        };
    }
}
