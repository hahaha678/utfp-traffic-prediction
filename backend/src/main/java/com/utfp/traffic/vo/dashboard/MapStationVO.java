package com.utfp.traffic.vo.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;

import java.math.BigDecimal;

/**
 * 地图监测卡口实时态势视图。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MapStationVO(
        Long id,
        String stationCode,
        String stationName,
        String district,
        BigDecimal longitude,
        BigDecimal latitude,
        Integer flowThreshold,
        BigDecimal speedThreshold,
        Integer flowCount,
        BigDecimal avgSpeed,
        Integer congestionLevel,
        String recordTime
) {
    public static MapStationVO from(RoadStation station, TrafficRecord latest) {
        return new MapStationVO(
                station.getId(),
                station.getStationCode(),
                station.getStationName(),
                station.getDistrict(),
                station.getLongitude(),
                station.getLatitude(),
                station.getFlowThreshold(),
                station.getSpeedThreshold(),
                latest != null ? latest.getFlowCount() : 0,
                latest != null ? latest.getAvgSpeed() : BigDecimal.ZERO,
                latest != null ? latest.getCongestionLevel() : 0,
                (latest != null && latest.getRecordTime() != null) ? latest.getRecordTime().toString() : null
        );
    }
}
