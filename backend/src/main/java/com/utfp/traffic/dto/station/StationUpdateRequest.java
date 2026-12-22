package com.utfp.traffic.dto.station;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;

/**
 * 更新卡口请求 DTO（所有字段均可选，支持局部更新）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StationUpdateRequest(
        String stationCode,
        String stationName,
        String district,
        BigDecimal longitude,
        BigDecimal latitude,
        Integer flowThreshold,
        BigDecimal speedThreshold,
        Integer status
) {}
