package com.utfp.traffic.vo.alert;

import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysUser;

import java.time.LocalDateTime;

public record AlertVO(
        Long id,
        Long stationId,
        String stationName,
        String district,
        String alertType,
        Integer severity,
        String message,
        String aiAdvice,
        Integer status,
        Long handlerId,
        String handlerName,
        String handleNote,
        LocalDateTime createdAt,
        LocalDateTime handledAt,
        int version
) {
    public static AlertVO from(CongestionAlert alert, RoadStation station, SysUser handler) {
        if (alert == null) {
            return null;
        }
        String handlerName = null;
        if (handler != null) {
            handlerName = (handler.getRealName() != null && !handler.getRealName().isBlank())
                    ? handler.getRealName()
                    : handler.getUsername();
        }
        return new AlertVO(
                alert.getId(),
                alert.getStationId(),
                station != null ? station.getStationName() : "未知卡口",
                station != null ? station.getDistrict() : "",
                alert.getAlertType(),
                alert.getSeverity(),
                alert.getMessage(),
                alert.getAiAdvice(),
                alert.getStatus(),
                alert.getHandlerId(),
                handlerName,
                alert.getHandleNote(),
                alert.getCreatedAt(),
                alert.getHandledAt(),
                alert.getVersion() != null ? alert.getVersion() : 0
        );
    }
}
