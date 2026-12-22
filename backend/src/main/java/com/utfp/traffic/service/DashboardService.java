package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.dashboard.DashboardSummaryVO;
import com.utfp.traffic.vo.dashboard.DistrictRankingVO;
import com.utfp.traffic.vo.dashboard.MapStationVO;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 交通态势监控大屏聚合查询与热点缓存编排服务。
 */
@Service
public class DashboardService {
    public static final String CACHE_KEY_SUMMARY = "utfp:dashboard:summary";
    public static final String CACHE_KEY_MAP_STATIONS = "utfp:dashboard:map-stations";
    public static final String CACHE_KEY_DISTRICT_RANKING = "utfp:dashboard:district-ranking";
    private static final Duration DASHBOARD_TTL = Duration.ofSeconds(30);

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final CacheAndLockService cacheAndLockService;
    private final ObjectMapper objectMapper;

    public DashboardService(RoadStationMapper stationMapper,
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

    public DashboardSummaryVO getSummary() {
        String json = cacheAndLockService.getOrLoad(CACHE_KEY_SUMMARY, DASHBOARD_TTL, () -> toJson(computeSummary()));
        try {
            return objectMapper.readValue(json, DashboardSummaryVO.class);
        } catch (Exception ex) {
            return computeSummary();
        }
    }

    public List<MapStationVO> getMapStations() {
        String json = cacheAndLockService.getOrLoad(CACHE_KEY_MAP_STATIONS, DASHBOARD_TTL, () -> toJson(computeMapStations()));
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return computeMapStations();
        }
    }

    public List<DistrictRankingVO> getDistrictRanking() {
        String json = cacheAndLockService.getOrLoad(CACHE_KEY_DISTRICT_RANKING, DASHBOARD_TTL, () -> toJson(computeDistrictRanking()));
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return computeDistrictRanking();
        }
    }

    private DashboardSummaryVO computeSummary() {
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
                    if (latest.getCongestionLevel() == 2) {
                        congestedCount++;
                    } else if (latest.getCongestionLevel() == 1) {
                        slowCount++;
                    }
                }
            }
        }

        Long pendingAlerts = alertMapper.selectCount(
                new LambdaQueryWrapper<CongestionAlert>().eq(CongestionAlert::getStatus, 0));

        double avgSpeed = speedCnt > 0
                ? BigDecimal.valueOf(speedSum / speedCnt).setScale(1, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        return new DashboardSummaryVO(
                totalFlow,
                avgSpeed,
                stations.size(),
                congestedCount,
                slowCount,
                pendingAlerts != null ? pendingAlerts : 0L,
                cacheAndLockService.getCacheMode()
        );
    }

    private List<MapStationVO> computeMapStations() {
        List<RoadStation> stations = stationMapper.selectList(
                new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStatus, 1).orderByAsc(RoadStation::getId));
        if (stations == null) {
            stations = Collections.emptyList();
        }
        Map<Long, TrafficRecord> latestByStation = loadLatestByStation();

        List<MapStationVO> result = new ArrayList<>(stations.size());
        for (RoadStation s : stations) {
            result.add(MapStationVO.from(s, latestByStation.get(s.getId())));
        }
        return result;
    }

    private List<DistrictRankingVO> computeDistrictRanking() {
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

        List<DistrictRankingVO> result = new ArrayList<>(grouped.size());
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
                        if (latest.getCongestionLevel() == 2) {
                            congestedCount++;
                        } else if (latest.getCongestionLevel() == 1) {
                            slowCount++;
                        }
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

            result.add(new DistrictRankingVO(
                    district,
                    stationCount,
                    congestedCount,
                    slowCount,
                    avgFlow,
                    avgSpeed,
                    loadRatio,
                    congestionIndex
            ));
        }

        result.sort(Comparator.comparingDouble(DistrictRankingVO::loadRatio).reversed()
                .thenComparing(Comparator.comparingInt(DistrictRankingVO::congestedCount).reversed())
                .thenComparing(DistrictRankingVO::district));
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
