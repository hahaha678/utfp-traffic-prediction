package com.utfp.traffic.vo.station;

import com.utfp.traffic.entity.TrafficRecord;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 卡口历史流量曲线记录 VO，字段名与原 {@link TrafficRecord} 响应 JSON 100% 保持一致。
 */
public record StationHistoryRecordVO(
        Long id,
        Long stationId,
        LocalDateTime recordTime,
        Integer flowCount,
        BigDecimal avgSpeed,
        BigDecimal occupancy,
        Integer congestionLevel
) {
    public static StationHistoryRecordVO from(TrafficRecord record) {
        if (record == null) {
            return null;
        }
        return new StationHistoryRecordVO(
                record.getId(),
                record.getStationId(),
                record.getRecordTime(),
                record.getFlowCount(),
                record.getAvgSpeed(),
                record.getOccupancy(),
                record.getCongestionLevel()
        );
    }
}
