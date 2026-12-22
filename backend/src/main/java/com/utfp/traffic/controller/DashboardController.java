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
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.*;

@Tag(name = "2. 交通态势监控大屏", description = "大屏核心 KPI 汇总与地图监测站点实时态势（支持 Redis/Caffeine 30s 热点缓存与 SingleFlight 防击穿）")
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    public static final String CACHE_KEY_SUMMARY = "utfp:dashboard:summary";
    public static final String CACHE_KEY_MAP_STATIONS = "utfp:dashboard:map-stations";
    public static final String CACHE_KEY_DISTRICT_RANKING = "utfp:dashboard:district-ranking";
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

    @Operation(summary = "获取大屏核心 KPI 汇总", description = "统计启用卡口近 24h 累计车流量、路网平均车速、拥堵/缓行卡口数及待处理预警数（30s 缓存 + SingleFlight 合并 + O(1) 批量聚合）")
    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary() {
        String json = cacheAndLockService.getOrLoad(CACHE_KEY_SUMMARY, DASHBOARD_TTL, () -> toJson(computeSummary()));
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, new TypeReference<>() {});
            return ApiResponse.ok(parsed);
        } catch (Exception ex) {
            return ApiResponse.ok(computeSummary());
        }
    }

    @Operation(summary = "获取地图监测卡口实时态势", description = "返回全部启用卡口坐标、阈值及最新车流量、车速与拥堵状态（30s 缓存 + SingleFlight 合并 + O(1) 批量查询）")
    @GetMapping("/map-stations")
    public ApiResponse<List<Map<String, Object>>> mapStations() {
        String json = cacheAndLockService.getOrLoad(CACHE_KEY_MAP_STATIONS, DASHBOARD_TTL, () -> toJson(computeMapStations()));
        try {
            List<Map<String, Object>> parsed = objectMapper.readValue(json, new TypeReference<>() {});
            return ApiResponse.ok(parsed);
        } catch (Exception ex) {
            return ApiResponse.ok(computeMapStations());
        }
    }

    @Operation(summary = "获取各行政区拥堵排名", description = "按行政区聚合启用卡口最新实时状态，计算平均负载率与综合拥堵指数并降序排列（30s 缓存 + SingleFlight 合并 + O(1) 批量查询）")
    @GetMapping("/district-ranking")
    public ApiResponse<List<Map<String, Object>>> districtRanking() {
        String json = cacheAndLockService.getOrLoad(CACHE_KEY_DISTRICT_RANKING, DASHBOARD_TTL, () -> toJson(computeDistrictRanking()));
        try {
            List<Map<String, Object>> parsed = objectMapper.readValue(json, new TypeReference<>() {});
            return ApiResponse.ok(parsed);
        } catch (Exception ex) {
            return ApiResponse.ok(computeDistrictRanking());
        }
    }

    private Map<String, Object> computeSummary() {
        List<RoadStation> stations = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStatus, 1));
        if (stations == null) {
            stations = Collections.emptyList();
        }
        Map<Long, TrafficRecord> latestByStation = loadLatestByStation();
        Map<Long, Long> sumFlowByStation = load24hFlowSumByStation();

        long totalFlow = 0;
        double speedSum = 0;
        int speedCnt = 0;
        int congestedCount = 0;
        int slowCount = 0;

        for (RoadStation s : stations) {
            TrafficRecord latest = latestByStation.get(s.getId());
            if (latest != null) {
                if (latest.getRecordTime() != null) {
                    long sumFlow = sumFlowByStation.getOrDefault(s.getId(), 0L);
                    // R2: 严格保持逐站 Math.round(sumFlow / 4.0) 累加，与基线口径完全一致
                    totalFlow += Math.round(sumFlow / 4.0);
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
        result.put("pendingAlerts", pendingAlerts != null ? pendingAlerts : 0L);
        result.put("cacheMode", cacheAndLockService.getCacheMode());
        return result;
    }

    private List<Map<String, Object>> computeMapStations() {
        List<RoadStation> stations = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStatus, 1).orderByAsc(RoadStation::getId));
        if (stations == null) {
            stations = Collections.emptyList();
        }
        Map<Long, TrafficRecord> latestByStation = loadLatestByStation();

        List<Map<String, Object>> result = new ArrayList<>(stations.size());
        for (RoadStation s : stations) {
            TrafficRecord latest = latestByStation.get(s.getId());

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
            item.put("recordTime", (latest != null && latest.getRecordTime() != null) ? latest.getRecordTime().toString() : null);
            result.add(item);
        }
        return result;
    }

    private List<Map<String, Object>> computeDistrictRanking() {
        List<RoadStation> stations = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStatus, 1));
        if (stations == null) {
            stations = Collections.emptyList();
        }
        Map<Long, TrafficRecord> latestByStation = loadLatestByStation();

        Map<String, List<RoadStation>> grouped = new LinkedHashMap<>();
        for (RoadStation s : stations) {
            String district = (s.getDistrict() != null && !s.getDistrict().isBlank())
                    ? s.getDistrict().trim()
                    : "未分区";
            grouped.computeIfAbsent(district, k -> new ArrayList<>()).add(s);
        }

        List<Map<String, Object>> result = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<RoadStation>> entry : grouped.entrySet()) {
            String district = entry.getKey();
            List<RoadStation> groupStations = entry.getValue();
            int stationCount = groupStations.size();
            int congestedCount = 0;
            int slowCount = 0;
            long flowSum = 0;
            int flowCnt = 0;
            double speedSum = 0.0;
            int speedCnt = 0;
            double loadRatioSum = 0.0;
            int loadRatioCnt = 0;

            for (RoadStation s : groupStations) {
                TrafficRecord latest = latestByStation.get(s.getId());
                if (latest != null) {
                    if (latest.getCongestionLevel() != null) {
                        if (latest.getCongestionLevel() == 2) congestedCount++;
                        else if (latest.getCongestionLevel() == 1) slowCount++;
                    }
                    if (latest.getFlowCount() != null) {
                        flowSum += latest.getFlowCount();
                        flowCnt++;
                        if (s.getFlowThreshold() != null && s.getFlowThreshold() > 0) {
                            loadRatioSum += (latest.getFlowCount() * 100.0) / s.getFlowThreshold();
                            loadRatioCnt++;
                        }
                    }
                    if (latest.getAvgSpeed() != null) {
                        speedSum += latest.getAvgSpeed().doubleValue();
                        speedCnt++;
                    }
                }
            }

            int avgFlow = flowCnt > 0 ? (int) Math.round((double) flowSum / flowCnt) : 0;
            double avgSpeed = speedCnt > 0
                    ? BigDecimal.valueOf(speedSum / speedCnt).setScale(1, RoundingMode.HALF_UP).doubleValue()
                    : 0.0;
            double loadRatio = loadRatioCnt > 0
                    ? BigDecimal.valueOf(loadRatioSum / loadRatioCnt).setScale(1, RoundingMode.HALF_UP).doubleValue()
                    : 0.0;
            double severityScore = stationCount > 0
                    ? (congestedCount * 100.0 + slowCount * 50.0) / stationCount
                    : 0.0;
            double congestionIndex = BigDecimal.valueOf(loadRatio * 0.7 + severityScore * 0.3)
                    .setScale(1, RoundingMode.HALF_UP)
                    .doubleValue();

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("district", district);
            item.put("stationCount", stationCount);
            item.put("congestedCount", congestedCount);
            item.put("slowCount", slowCount);
            item.put("avgFlow", avgFlow);
            item.put("avgSpeed", avgSpeed);
            item.put("loadRatio", loadRatio);
            item.put("congestionIndex", congestionIndex);
            result.add(item);
        }

        result.sort((a, b) -> {
            int cmp = Double.compare(((Number) b.get("loadRatio")).doubleValue(), ((Number) a.get("loadRatio")).doubleValue());
            if (cmp != 0) return cmp;
            cmp = Integer.compare(((Number) b.get("congestedCount")).intValue(), ((Number) a.get("congestedCount")).intValue());
            if (cmp != 0) return cmp;
            return String.valueOf(a.get("district")).compareTo(String.valueOf(b.get("district")));
        });
        return result;
    }

    private Map<Long, TrafficRecord> loadLatestByStation() {
        List<TrafficRecord> rows = recordMapper.selectLatestForEnabledStations();
        Map<Long, TrafficRecord> map = new HashMap<>();
        if (rows == null) {
            return map;
        }
        for (TrafficRecord rec : rows) {
            if (rec != null && rec.getStationId() != null) {
                map.put(rec.getStationId(), rec);
            }
        }
        return map;
    }

    private Map<Long, Long> load24hFlowSumByStation() {
        List<Map<String, Object>> rows = recordMapper.select24hFlowSumForEnabledStations();
        Map<Long, Long> map = new HashMap<>();
        if (rows == null) {
            return map;
        }
        for (Map<String, Object> row : rows) {
            if (row == null) {
                continue;
            }
            Long stationId = extractLong(row, "stationId", "station_id");
            Long sumFlow = extractLong(row, "sumFlow", "sum_flow");
            if (stationId != null) {
                map.put(stationId, sumFlow != null ? sumFlow : 0L);
            }
        }
        return map;
    }

    private Long extractLong(Map<String, Object> row, String primaryKey, String fallbackKey) {
        Object val = row.get(primaryKey);
        if (val == null) {
            val = row.get(fallbackKey);
        }
        if (val == null) {
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (entry.getKey() != null && (entry.getKey().equalsIgnoreCase(primaryKey)
                        || entry.getKey().equalsIgnoreCase(fallbackKey))) {
                    val = entry.getValue();
                    break;
                }
            }
        }
        if (val == null) {
            return null;
        }
        if (val instanceof Number num) {
            return num.longValue();
        }
        try {
            return Long.parseLong(val.toString().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化大屏缓存数据失败", ex);
        }
    }
}
