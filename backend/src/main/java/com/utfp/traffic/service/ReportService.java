package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.report.AlertReportRowVO;
import com.utfp.traffic.vo.report.TrafficReportRowVO;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 统计报表 CSV 流式导出领域服务。
 */
@Service
public class ReportService {
    public static final int DEFAULT_TRAFFIC_EXPORT_LIMIT = 500;
    public static final int MAX_TRAFFIC_EXPORT_ROWS = 5000;
    public static final int DEFAULT_ALERT_EXPORT_MAX_ROWS = 5000;

    private static final DateTimeFormatter CSV_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String UTF8_BOM = "\uFEFF";
    private static final CSVFormat CSV_EXPORT_FORMAT = CSVFormat.DEFAULT.builder()
            .setRecordSeparator("\n")
            .get();

    private static final String[] TRAFFIC_HEADERS = {
            "卡口编号", "卡口名称", "行政区", "采集时间", "车流量(辆/h)", "平均车速(km/h)", "车道占有率(%)", "拥堵等级"
    };
    private static final String[] ALERT_HEADERS = {
            "工单ID", "卡口名称", "行政区", "预警类型", "严重程度", "预警详情", "状态", "处置人", "处置说明", "创建时间", "处置时间"
    };

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final SysUserMapper userMapper;

    public ReportService(RoadStationMapper stationMapper,
                         TrafficRecordMapper recordMapper,
                         CongestionAlertMapper alertMapper,
                         SysUserMapper userMapper) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
        this.userMapper = userMapper;
    }

    public StreamingResponseBody exportTrafficReportStream(Long stationId, String district, Integer limit) {
        int safeLimit = (limit == null)
                ? DEFAULT_TRAFFIC_EXPORT_LIMIT
                : Math.min(Math.max(limit, 1), MAX_TRAFFIC_EXPORT_ROWS);
        String normalizedDistrict = (district != null && !district.isBlank()) ? district.trim() : null;
        boolean hasStationFilter = (stationId != null || normalizedDistrict != null);

        Map<Long, RoadStation> stationMap;
        List<TrafficRecord> records;

        if (hasStationFilter) {
            LambdaQueryWrapper<RoadStation> stationQw = new LambdaQueryWrapper<>();
            if (stationId != null) {
                stationQw.eq(RoadStation::getId, stationId);
            }
            if (normalizedDistrict != null) {
                stationQw.eq(RoadStation::getDistrict, normalizedDistrict);
            }
            stationMap = indexStations(stationMapper.selectList(stationQw));
            if (stationMap.isEmpty()) {
                records = Collections.emptyList();
            } else {
                LambdaQueryWrapper<TrafficRecord> recQw = new LambdaQueryWrapper<>();
                if (stationMap.size() == 1) {
                    recQw.eq(TrafficRecord::getStationId, stationMap.keySet().iterator().next());
                } else {
                    recQw.in(TrafficRecord::getStationId, stationMap.keySet());
                }
                recQw.orderByDesc(TrafficRecord::getRecordTime);
                IPage<TrafficRecord> pageData = recordMapper.selectPage(Page.of(1, safeLimit, false), recQw);
                records = (pageData != null && pageData.getRecords() != null)
                        ? pageData.getRecords()
                        : Collections.emptyList();
            }
        } else {
            LambdaQueryWrapper<TrafficRecord> recQw = new LambdaQueryWrapper<TrafficRecord>()
                    .orderByDesc(TrafficRecord::getRecordTime);
            IPage<TrafficRecord> pageData = recordMapper.selectPage(Page.of(1, safeLimit, false), recQw);
            records = (pageData != null && pageData.getRecords() != null)
                    ? pageData.getRecords()
                    : Collections.emptyList();

            Set<Long> stationIds = new LinkedHashSet<>();
            for (TrafficRecord rec : records) {
                if (rec != null && rec.getStationId() != null) {
                    stationIds.add(rec.getStationId());
                }
            }
            stationMap = loadStationsByIds(stationIds);
        }

        List<TrafficReportRowVO> rows = new ArrayList<>(records.size());
        for (TrafficRecord rec : records) {
            RoadStation st = stationMap.get(rec.getStationId());
            rows.add(TrafficReportRowVO.from(rec, st, CSV_DT_FMT));
        }

        return outputStream -> {
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8));
                 CSVPrinter printer = new CSVPrinter(writer, CSV_EXPORT_FORMAT)) {
                writer.write(UTF8_BOM);
                printer.printRecord((Object[]) TRAFFIC_HEADERS);
                for (TrafficReportRowVO row : rows) {
                    printer.printRecord(
                            sanitizeCsvFormula(row.stationCode()),
                            sanitizeCsvFormula(row.stationName()),
                            sanitizeCsvFormula(row.district()),
                            sanitizeCsvFormula(row.recordTime()),
                            sanitizeCsvFormula(row.flowCount()),
                            sanitizeCsvFormula(row.avgSpeed()),
                            sanitizeCsvFormula(row.occupancy()),
                            sanitizeCsvFormula(row.congestionLevelLabel())
                    );
                }
                printer.flush();
            }
        };
    }

    public StreamingResponseBody exportAlertsReportStream(Integer status, Long stationId) {
        return exportAlertsReportStream(status, stationId, DEFAULT_ALERT_EXPORT_MAX_ROWS);
    }

    public StreamingResponseBody exportAlertsReportStream(Integer status, Long stationId, int maxRows) {
        int safeMaxRows = Math.min(Math.max(maxRows, 1), DEFAULT_ALERT_EXPORT_MAX_ROWS);
        LambdaQueryWrapper<CongestionAlert> alertQw = new LambdaQueryWrapper<>();
        if (status != null) {
            alertQw.eq(CongestionAlert::getStatus, status);
        }
        if (stationId != null) {
            alertQw.eq(CongestionAlert::getStationId, stationId);
        }
        alertQw.orderByAsc(CongestionAlert::getStatus)
               .orderByDesc(CongestionAlert::getCreatedAt);

        IPage<CongestionAlert> alertPage = alertMapper.selectPage(Page.of(1, safeMaxRows, false), alertQw);
        List<CongestionAlert> alerts = (alertPage != null && alertPage.getRecords() != null)
                ? alertPage.getRecords()
                : Collections.emptyList();

        Set<Long> stationIds = new LinkedHashSet<>();
        Set<Long> userIds = new LinkedHashSet<>();
        for (CongestionAlert alert : alerts) {
            if (alert != null) {
                if (alert.getStationId() != null) {
                    stationIds.add(alert.getStationId());
                }
                if (alert.getHandlerId() != null) {
                    userIds.add(alert.getHandlerId());
                }
            }
        }

        Map<Long, RoadStation> stationMap = loadStationsByIds(stationIds);
        Map<Long, SysUser> userMap = loadUsersByIds(userIds);

        List<AlertReportRowVO> rows = new ArrayList<>(alerts.size());
        for (CongestionAlert alert : alerts) {
            RoadStation st = stationMap.get(alert.getStationId());
            SysUser handler = alert.getHandlerId() != null ? userMap.get(alert.getHandlerId()) : null;
            rows.add(AlertReportRowVO.from(alert, st, handler, CSV_DT_FMT));
        }

        return outputStream -> {
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8));
                 CSVPrinter printer = new CSVPrinter(writer, CSV_EXPORT_FORMAT)) {
                writer.write(UTF8_BOM);
                printer.printRecord((Object[]) ALERT_HEADERS);
                for (AlertReportRowVO row : rows) {
                    printer.printRecord(
                            sanitizeCsvFormula(row.id()),
                            sanitizeCsvFormula(row.stationName()),
                            sanitizeCsvFormula(row.district()),
                            sanitizeCsvFormula(row.alertTypeLabel()),
                            sanitizeCsvFormula(row.severityLabel()),
                            sanitizeCsvFormula(row.message()),
                            sanitizeCsvFormula(row.statusLabel()),
                            sanitizeCsvFormula(row.handlerName()),
                            sanitizeCsvFormula(row.handleNote()),
                            sanitizeCsvFormula(row.createdAt()),
                            sanitizeCsvFormula(row.handledAt())
                    );
                }
                printer.flush();
            }
        };
    }

    /**
     * CSV 公式注入防护：对以 =, +, -, @, \t, \r 开头的单元格前置单引号中和公式执行。
     */
    public static String sanitizeCsvFormula(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        if (text.isEmpty()) {
            return "";
        }
        char first = text.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + text;
        }
        return text;
    }

    /**
     * 单元格级公式防护 + RFC 4180 转义（向后兼容 {@code ReportController.escapeCsvCell}）。
     */
    public static String escapeCsvCell(Object value) {
        String text = sanitizeCsvFormula(value);
        if (text.isEmpty()) {
            return "";
        }
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }

    private Map<Long, RoadStation> loadStationsByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return indexStations(stationMapper.selectBatchIds(ids));
    }

    private Map<Long, RoadStation> indexStations(List<RoadStation> stations) {
        if (stations == null || stations.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, RoadStation> map = new HashMap<>(stations.size() * 2);
        for (RoadStation st : stations) {
            if (st != null && st.getId() != null) {
                map.put(st.getId(), st);
            }
        }
        return map;
    }

    private Map<Long, SysUser> loadUsersByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        List<SysUser> users = userMapper.selectBatchIds(ids);
        if (users == null || users.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, SysUser> map = new HashMap<>(users.size() * 2);
        for (SysUser user : users) {
            if (user != null && user.getId() != null) {
                map.put(user.getId(), user);
            }
        }
        return map;
    }
}
