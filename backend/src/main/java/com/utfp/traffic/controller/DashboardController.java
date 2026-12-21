package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.*;

@Tag(name = "2. 交通态势监控大屏", description = "大屏核心 KPI 汇总与地图监测站点实时态势（支持 Redis/Caffeine 30s 热点缓存）")
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    public static final String CACHE_KEY_SUMMARY = "utfp:dashboard:summary";
    public static final String CACHE_KEY_MAP_STATIONS = "utfp:dashboard:map-stations";
    private static final Duration DASHBOARD_TTL = Duration.ofSeconds(30);

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final CacheAndLockService cacheAndLockService;
    private final ObjectMapper objectMapper;

    public DashboardController(RoadStationMapper stationMapper,
                               TrafficRecordMapper recordMapper,
                               CongestionAlertMapper alertMapper,
                               CacheAndLockService cacheAndLockService,
                               ObjectMapper objectMapper) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary() {
        String cached = cacheAndLockService.getCache(CACHE_KEY_SUMMARY);
        if (cached != null) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(cached, new TypeReference<>() {});
                return ApiResponse.ok(parsed);
            } catch (Exception ignored) {}
        }

        List<RoadStation> stations = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStatus, 1));
        long totalFlow = 0;
        double speedSum = 0;
        int speedCnt = 0;
        int congestedCount = 0;
        int slowCount = 0;

        for (RoadStation s : stations) {
            TrafficRecord latest = recordMapper.selectOne(
                    new LambdaQueryWrapper<TrafficRecord>()
                            .eq(TrafficRecord::getStationId, s.getId())
                            .orderByDesc(TrafficRecord::getRecordTime)
                            .last("LIMIT 1"));
            if (latest != null) {
                if (latest.getRecordTime() != null) {
                    Long sumFlow = recordMapper.sumFlowSince(s.getId(), latest.getRecordTime().minusHours(24));
                    totalFlow += Math.round((sumFlow != null ? sumFlow : 0L) / 4.0);
                } else {
                    totalFlow += latest.getFlowCount() != null ? latest.getFlowCount() : 0L;
                }
                if (latest.getAvgSpeed() != null) {
                    speedSum += latest.getAvgSpeed().doubleValue();
                    speedCnt++;
                }
                if (latest.getCongestionLevel() != null) {
                    if (latest.getCongestionLevel() == 2) congestedCount++;
                    else if (latest.getCongestionLevel() == 1) slowCount++;
                }
            }
        }

        Long pendingAlerts = alertMapper.selectCount(
                new LambdaQueryWrapper<CongestionAlert>().eq(CongestionAlert::getStatus, 0));

        double avgSpeed = speedCnt > 0
                ? BigDecimal.valueOf(speedSum / speedCnt).setScale(1, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("totalFlow", totalFlow);
        result.put("avgSpeed", avgSpeed);
        result.put("totalStations", stations.size());
        result.put("congestedStations", congestedCount);
        result.put("slowStations", slowCount);
        result.put("pendingAlerts", pendingAlerts);
        result.put("cacheMode", cacheAndLockService.getCacheMode());

        try {
            cacheAndLockService.putCache(CACHE_KEY_SUMMARY, objectMapper.writeValueAsString(result), DASHBOARD_TTL);
        } catch (Exception ignored) {}

        return ApiResponse.ok(result);
    }

    @GetMapping("/map-stations")
    public ApiResponse<List<Map<String, Object>>> mapStations() {
        String cached = cacheAndLockService.getCache(CACHE_KEY_MAP_STATIONS);
        if (cached != null) {
            try {
                List<Map<String, Object>> parsed = objectMapper.readValue(cached, new TypeReference<>() {});
                return ApiResponse.ok(parsed);
            } catch (Exception ignored) {}
        }

        List<RoadStation> stations = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStatus, 1).orderByAsc(RoadStation::getId));
        List<Map<String, Object>> result = new ArrayList<>();
        for (RoadStation s : stations) {
            TrafficRecord latest = recordMapper.selectOne(
                    new LambdaQueryWrapper<TrafficRecord>()
                            .eq(TrafficRecord::getStationId, s.getId())
                            .orderByDesc(TrafficRecord::getRecordTime)
                            .last("LIMIT 1"));

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", s.getId());
            item.put("stationCode", s.getStationCode());
            item.put("stationName", s.getStationName());
            item.put("district", s.getDistrict());
            item.put("longitude", s.getLongitude());
            item.put("latitude", s.getLatitude());
            item.put("flowThreshold", s.getFlowThreshold());
            item.put("speedThreshold", s.getSpeedThreshold());
            item.put("flowCount", latest != null ? latest.getFlowCount() : 0);
            item.put("avgSpeed", latest != null ? latest.getAvgSpeed() : BigDecimal.ZERO);
            item.put("congestionLevel", latest != null ? latest.getCongestionLevel() : 0);
            item.put("recordTime", latest != null ? latest.getRecordTime().toString() : null);
            result.add(item);
        }

        try {
            cacheAndLockService.putCache(CACHE_KEY_MAP_STATIONS, objectMapper.writeValueAsString(result), DASHBOARD_TTL);
        } catch (Exception ignored) {}

        return ApiResponse.ok(result);
    }
}
