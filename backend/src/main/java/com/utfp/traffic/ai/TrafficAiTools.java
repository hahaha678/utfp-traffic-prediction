package com.utfp.traffic.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Spring AI @Tool 业务工具集：
 * 允许 DeepSeek 大模型在生成疏导预案与回答调度员追问时，主动反查 MySQL 中的真实路网态势与历史处置案例。
 */
@Component
public class TrafficAiTools {
    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;

    public TrafficAiTools(RoadStationMapper stationMapper,
                          TrafficRecordMapper recordMapper,
                          CongestionAlertMapper alertMapper) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
    }

    @Tool(description = "查询指定监测卡口的最新实时交通指标（流量、车速、车道占有率、拥堵等级与阈值）")
    public String queryStationRealtimeStatus(
            @ToolParam(description = "监测卡口 ID") Long stationId) {
        if (stationId == null) return "未提供卡口 ID";
        RoadStation st = stationMapper.selectById(stationId);
        if (st == null) return "未找到卡口 #" + stationId;
        TrafficRecord latest = findLatestRecord(stationId);
        if (latest == null) {
            return String.format("%s（%s）暂无实时监测记录，流量阈值 %d 辆/h。",
                    st.getStationName(), st.getDistrict(), st.getFlowThreshold());
        }
        String level = latest.getCongestionLevel() == 2 ? "拥堵" : (latest.getCongestionLevel() == 1 ? "缓行" : "畅通");
        return String.format("%s（%s，编码 %s）：最新采样时间 %s，实时流量 %d 辆/h（阈值 %d），平均车速 %.1f km/h，车道占有率 %.1f%%，状态=%s。",
                st.getStationName(), st.getDistrict(), st.getStationCode(), latest.getRecordTime(),
                latest.getFlowCount(), st.getFlowThreshold(),
                latest.getAvgSpeed() != null ? latest.getAvgSpeed().doubleValue() : 0.0,
                latest.getOccupancy() != null ? latest.getOccupancy().doubleValue() : 0.0,
                level);
    }

    @Tool(description = "查询指定行政区内全部在线监测卡口的实时路况，用于判断上下游空间外溢拥堵风险")
    public String queryDistrictNearbyTraffic(
            @ToolParam(description = "行政区名称，如 历下区、市中区、槐荫区、天桥区、历城区") String district) {
        if (district == null || district.isBlank()) return "未提供行政区名称";
        List<RoadStation> stations = stationMapper.selectList(new LambdaQueryWrapper<RoadStation>()
                .eq(RoadStation::getStatus, 1)
                .eq(RoadStation::getDistrict, district.trim())
                .orderByAsc(RoadStation::getId));
        if (stations.isEmpty()) return district + " 暂无在线卡口";

        return stations.stream().map(st -> {
            TrafficRecord rec = findLatestRecord(st.getId());
            if (rec == null) return st.getStationName() + "：无记录";
            String lvl = rec.getCongestionLevel() == 2 ? "拥堵" : (rec.getCongestionLevel() == 1 ? "缓行" : "畅通");
            return String.format("%s（流量 %d 辆/h，均速 %.1f km/h，%s）",
                    st.getStationName(), rec.getFlowCount(),
                    rec.getAvgSpeed() != null ? rec.getAvgSpeed().doubleValue() : 0.0, lvl);
        }).collect(Collectors.joining("；"));
    }

    @Tool(description = "查询指定卡口最近已处置完结的历史拥堵案例与人工疏导措施，供本次预案参考")
    public String queryRecentHandledCases(
            @ToolParam(description = "监测卡口 ID") Long stationId) {
        Page<CongestionAlert> page = alertMapper.selectPage(
                Page.of(1, 3, false),
                new LambdaQueryWrapper<CongestionAlert>()
                        .eq(stationId != null, CongestionAlert::getStationId, stationId)
                        .eq(CongestionAlert::getStatus, 1)
                        .orderByDesc(CongestionAlert::getHandledAt));
        List<CongestionAlert> list = (page != null && page.getRecords() != null)
                ? page.getRecords()
                : Collections.emptyList();
        if (list.isEmpty()) return "该卡口暂无历史完结处置案例。";
        return list.stream()
                .map(a -> String.format("工单#%d（%s）：%s", a.getId(), a.getHandledAt(), a.getHandleNote()))
                .collect(Collectors.joining(" | "));
    }

    private TrafficRecord findLatestRecord(Long stationId) {
        Page<TrafficRecord> page = recordMapper.selectPage(
                Page.of(1, 1, false),
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, stationId)
                        .orderByDesc(TrafficRecord::getRecordTime));
        if (page == null || page.getRecords() == null || page.getRecords().isEmpty()) {
            return null;
        }
        return page.getRecords().get(0);
    }
}
