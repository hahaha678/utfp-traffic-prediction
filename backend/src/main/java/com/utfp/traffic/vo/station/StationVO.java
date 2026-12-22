package com.utfp.traffic.vo.station;

import com.utfp.traffic.entity.RoadStation;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 卡口信息视图 VO，字段名与原 {@link RoadStation} 响应 JSON 100% 保持一致。
 */
public record StationVO(
        Long id,
        String stationCode,
        String stationName,
        String district,
        BigDecimal longitude,
        BigDecimal latitude,
        Integer flowThreshold,
        BigDecimal speedThreshold,
        Integer status,
        LocalDateTime createdAt
) {
    public static StationVO from(RoadStation station) {
        if (station == null) {
            return null;
        }
        return new StationVO(
                station.getId(),
                station.getStationCode(),
                station.getStationName(),
                station.getDistrict(),
                station.getLongitude(),
                station.getLatitude(),
                station.getFlowThreshold(),
                station.getSpeedThreshold(),
                station.getStatus(),
                station.getCreatedAt()
        );
    }
}
