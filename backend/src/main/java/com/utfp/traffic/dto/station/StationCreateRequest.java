package com.utfp.traffic.dto.station;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;

/**
 * 新增卡口请求 DTO。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StationCreateRequest(
        String stationCode,
        String stationName,
        String district,
        BigDecimal longitude,
        BigDecimal latitude,
        Integer flowThreshold,
        BigDecimal speedThreshold,
        Integer status
) {}
