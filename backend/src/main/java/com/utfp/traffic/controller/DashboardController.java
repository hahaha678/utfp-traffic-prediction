package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

@Tag(name = "2. 交通态势监控大屏", description = "大屏核心 KPI 汇总与地图监测站点实时态势")
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;

    public DashboardController(RoadStationMapper stationMapper, TrafficRecordMapper recordMapper, CongestionAlertMapper alertMapper) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
    }

    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary() {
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
                totalFlow += latest.getFlowCount() * 12L;
                speedSum += latest.getAvgSpeed().doubleValue();
                speedCnt++;
                if (latest.getCongestionLevel() == 2) congestedCount++;
                else if (latest.getCongestionLevel() == 1) slowCount++;
            }
        }

        Long pendingAlerts = alertMapper.selectCount(
                new LambdaQueryWrapper<CongestionAlert>().eq(CongestionAlert::getStatus, 0));

        double avgSpeed = speedCnt > 0
                ? BigDecimal.valueOf(speedSum / speedCnt).setScale(1, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        return ApiResponse.ok(Map.of(
                "totalFlow", totalFlow,
                "avgSpeed", avgSpeed,
                "totalStations", stations.size(),
                "congestedStations", congestedCount,
                "slowStations", slowCount,
                "pendingAlerts", pendingAlerts
        ));
    }

    @GetMapping("/map-stations")
    public ApiResponse<List<Map<String, Object>>> mapStations() {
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
        return ApiResponse.ok(result);
    }
}
