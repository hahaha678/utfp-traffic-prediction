package com.utfp.traffic.vo.alert;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.utfp.traffic.entity.CongestionAlert;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record DispatchAlertVO(
        boolean created,
        boolean duplicateDetected,
        CongestionAlert alert,
        CongestionAlert existingAlert
) {
    public static DispatchAlertVO created(CongestionAlert alert) {
        return new DispatchAlertVO(true, false, alert, null);
    }

    public static DispatchAlertVO duplicate(CongestionAlert existingAlert) {
        return new DispatchAlertVO(false, true, null, existingAlert);
    }
}
