package com.utfp.traffic.vo.user;

public record HealthVO(
        String status,
        String service
) {
    public static HealthVO from(String status, String service) {
        return new HealthVO(status, service);
    }
}
