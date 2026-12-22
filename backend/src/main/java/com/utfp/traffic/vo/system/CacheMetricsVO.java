package com.utfp.traffic.vo.system;

import java.util.Map;

/**
 * 热点缓存与 SingleFlight 观测指标视图。
 */
public record CacheMetricsVO(
        long hits,
        long misses,
        long dbLoads,
        double hitRate,
        long singleFlightCoalesced
) {
    public static CacheMetricsVO from(Map<String, Object> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return new CacheMetricsVO(0L, 0L, 0L, 0.0, 0L);
        }
        return new CacheMetricsVO(
                toLong(snapshot.get("hits")),
                toLong(snapshot.get("misses")),
                toLong(snapshot.get("dbLoads")),
                toDouble(snapshot.get("hitRate")),
                toLong(snapshot.get("singleFlightCoalesced"))
        );
    }

    private static long toLong(Object val) {
        return val instanceof Number num ? num.longValue() : 0L;
    }

    private static double toDouble(Object val) {
        return val instanceof Number num ? num.doubleValue() : 0.0;
    }
}
