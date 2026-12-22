package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.service.DashboardService;
import com.utfp.traffic.vo.dashboard.DashboardSummaryVO;
import com.utfp.traffic.vo.dashboard.DistrictRankingVO;
import com.utfp.traffic.vo.dashboard.MapStationVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "2. 交通态势监控大屏", description = "大屏核心 KPI 汇总与地图监测站点实时态势（支持 Redis/Caffeine 30s 热点缓存与 SingleFlight 防击穿）")
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    public static final String CACHE_KEY_SUMMARY = DashboardService.CACHE_KEY_SUMMARY;
    public static final String CACHE_KEY_MAP_STATIONS = DashboardService.CACHE_KEY_MAP_STATIONS;
    public static final String CACHE_KEY_DISTRICT_RANKING = DashboardService.CACHE_KEY_DISTRICT_RANKING;

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @Operation(summary = "获取大屏核心 KPI 汇总", description = "统计启用卡口近 24h 累计车流量、路网平均车速、拥堵/缓行卡口数及待处理预警数（30s 缓存 + SingleFlight 合并 + O(1) 批量聚合）")
    @GetMapping("/summary")
    public ApiResponse<DashboardSummaryVO> summary() {
        return ApiResponse.ok(dashboardService.getSummary());
    }

    @Operation(summary = "获取地图监测卡口实时态势", description = "返回全部启用卡口坐标、阈值及最新车流量、车速与拥堵状态（30s 缓存 + SingleFlight 合并 + O(1) 批量查询）")
    @GetMapping("/map-stations")
    public ApiResponse<List<MapStationVO>> mapStations() {
        return ApiResponse.ok(dashboardService.getMapStations());
    }

    @Operation(summary = "获取各行政区拥堵排名", description = "按行政区聚合启用卡口最新实时状态，计算平均负载率与综合拥堵指数并降序排列（30s 缓存 + SingleFlight 合并 + O(1) 批量查询）")
    @GetMapping("/district-ranking")
    public ApiResponse<List<DistrictRankingVO>> districtRanking() {
        return ApiResponse.ok(dashboardService.getDistrictRanking());
    }
}
