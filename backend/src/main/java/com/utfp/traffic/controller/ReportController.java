package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AsyncAuditLogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Tag(name = "8. 统计报表导出", description = "历史流量监测与拥堵预警工单统计 CSV 报表导出")
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {
    private static final DateTimeFormatter CSV_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String UTF8_BOM = "\uFEFF";
    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final SysUserMapper userMapper;
    private final SysAuditLogMapper auditLogMapper;
    private final AsyncAuditLogService asyncAuditLogService;

    public ReportController(RoadStationMapper stationMapper,
                            TrafficRecordMapper recordMapper,
                            CongestionAlertMapper alertMapper,
                            SysUserMapper userMapper,
                            SysAuditLogMapper auditLogMapper) {
        this(stationMapper, recordMapper, alertMapper, userMapper, auditLogMapper, null);
    }

    @Autowired
    public ReportController(RoadStationMapper stationMapper,
                            TrafficRecordMapper recordMapper,
                            CongestionAlertMapper alertMapper,
                            SysUserMapper userMapper,
                            SysAuditLogMapper auditLogMapper,
                            AsyncAuditLogService asyncAuditLogService) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
        this.userMapper = userMapper;
        this.auditLogMapper = auditLogMapper;
        this.asyncAuditLogService = asyncAuditLogService;
    }

    @Operation(summary = "导出历史流量统计报表 (CSV)",
            description = "按卡口或行政区筛选历史交通流量监测数据，导出 UTF-8（带 BOM）编码的 CSV 文件")
    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 15, windowSeconds = 60, key = "reports:traffic-export")
    @GetMapping("/traffic-export")
    public ResponseEntity<byte[]> exportTrafficReport(
            @RequestParam(required = false) Long stationId,
            @RequestParam(required = false) String district,
            @RequestParam(defaultValue = "500") Integer limit,
            Authentication auth,
            HttpServletRequest httpReq) {
        int safeLimit = (limit == null) ? 500 : Math.min(Math.max(limit, 1), 5000);
        String normalizedDistrict = (district != null && !district.isBlank()) ? district.trim() : null;

        LambdaQueryWrapper<RoadStation> stationQw = new LambdaQueryWrapper<>();
        if (stationId != null) {
            stationQw.eq(RoadStation::getId, stationId);
        }
        if (normalizedDistrict != null) {
            stationQw.eq(RoadStation::getDistrict, normalizedDistrict);
        }
        List<RoadStation> stations = stationMapper.selectList(stationQw);
        Map<Long, RoadStation> stationMap = new HashMap<>();
        if (stations != null) {
            for (RoadStation st : stations) {
                stationMap.put(st.getId(), st);
            }
        }

        boolean hasStationFilter = (stationId != null || normalizedDistrict != null);
        List<TrafficRecord> records;
        if (hasStationFilter && stationMap.isEmpty()) {
            records = Collections.emptyList();
        } else {
            LambdaQueryWrapper<TrafficRecord> recQw = new LambdaQueryWrapper<>();
            if (hasStationFilter) {
                if (stationMap.size() == 1) {
                    recQw.eq(TrafficRecord::getStationId, stationMap.keySet().iterator().next());
                } else {
                    recQw.in(TrafficRecord::getStationId, stationMap.keySet());
                }
            }
            recQw.orderByDesc(TrafficRecord::getRecordTime)
                 .last("LIMIT " + safeLimit);
            List<TrafficRecord> queried = recordMapper.selectList(recQw);
            records = queried != null ? queried : Collections.emptyList();
        }

        StringBuilder csv = new StringBuilder(UTF8_BOM);
        csv.append("卡口编号,卡口名称,行政区,采集时间,车流量(辆/h),平均车速(km/h),车道占有率(%),拥堵等级\n");
        for (TrafficRecord rec : records) {
            RoadStation st = stationMap.get(rec.getStationId());
            appendCsvRow(csv,
                    st != null ? st.getStationCode() : "",
                    st != null ? st.getStationName() : "",
                    st != null ? st.getDistrict() : "",
                    formatTime(rec.getRecordTime()),
                    rec.getFlowCount(),
                    rec.getAvgSpeed(),
                    rec.getOccupancy(),
                    formatCongestionLevel(rec.getCongestionLevel()));
        }

        String target = String.format("导出历史流量报表（stationId=%s, district=%s, limit=%d），共 %d 条",
                stationId != null ? stationId : "全部",
                normalizedDistrict != null ? normalizedDistrict : "全部",
                safeLimit,
                records.size());
        writeAuditLog(auth, httpReq, "EXPORT_TRAFFIC_REPORT", target);

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"traffic_report.csv\"")
                .contentType(TEXT_CSV_UTF8)
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Operation(summary = "导出拥堵预警统计报表 (CSV)",
            description = "按工单状态或卡口筛选拥堵预警工单，关联卡口与处置人信息并导出 UTF-8（带 BOM）编码的 CSV 文件")
    @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 15, windowSeconds = 60, key = "reports:alerts-export")
    @GetMapping("/alerts-export")
    public ResponseEntity<byte[]> exportAlertsReport(
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) Long stationId,
            Authentication auth,
            HttpServletRequest httpReq) {
        LambdaQueryWrapper<CongestionAlert> alertQw = new LambdaQueryWrapper<>();
        if (status != null) {
            alertQw.eq(CongestionAlert::getStatus, status);
        }
        if (stationId != null) {
            alertQw.eq(CongestionAlert::getStationId, stationId);
        }
        alertQw.orderByAsc(CongestionAlert::getStatus)
               .orderByDesc(CongestionAlert::getCreatedAt);
        List<CongestionAlert> queriedAlerts = alertMapper.selectList(alertQw);
        List<CongestionAlert> alerts = queriedAlerts != null ? queriedAlerts : Collections.emptyList();

        Map<Long, RoadStation> stationMap = new HashMap<>();
        List<RoadStation> stations = stationMapper.selectList(null);
        if (stations != null) {
            for (RoadStation st : stations) {
                stationMap.put(st.getId(), st);
            }
        }

        Map<Long, SysUser> userMap = new HashMap<>();
        List<SysUser> users = userMapper.selectList(null);
        if (users != null) {
            for (SysUser u : users) {
                userMap.put(u.getId(), u);
            }
        }

        StringBuilder csv = new StringBuilder(UTF8_BOM);
        csv.append("工单ID,卡口名称,行政区,预警类型,严重程度,预警详情,状态,处置人,处置说明,创建时间,处置时间\n");
        for (CongestionAlert alert : alerts) {
            RoadStation st = stationMap.get(alert.getStationId());
            SysUser handler = alert.getHandlerId() != null ? userMap.get(alert.getHandlerId()) : null;
            String handlerName = "";
            if (handler != null) {
                handlerName = (handler.getRealName() != null && !handler.getRealName().isBlank())
                        ? handler.getRealName()
                        : (handler.getUsername() != null ? handler.getUsername() : "");
            }

            appendCsvRow(csv,
                    alert.getId(),
                    st != null ? st.getStationName() : "未知卡口",
                    st != null ? st.getDistrict() : "",
                    "PREDICTED".equals(alert.getAlertType()) ? "预测前瞻" : "实时拥堵",
                    formatSeverity(alert.getSeverity()),
                    alert.getMessage(),
                    Integer.valueOf(1).equals(alert.getStatus()) ? "已处理" : "待处理",
                    handlerName,
                    alert.getHandleNote(),
                    formatTime(alert.getCreatedAt()),
                    formatTime(alert.getHandledAt()));
        }

        String target = String.format("导出预警统计报表（status=%s, stationId=%s），共 %d 条",
                status != null ? status : "全部",
                stationId != null ? stationId : "全部",
                alerts.size());
        writeAuditLog(auth, httpReq, "EXPORT_ALERT_REPORT", target);

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"alerts_report.csv\"")
                .contentType(TEXT_CSV_UTF8)
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String escapeCsvCell(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        if (text.isEmpty()) {
            return "";
        }
        char first = text.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            text = "'" + text;
        }
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            text = "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }

    private static void appendCsvRow(StringBuilder sb, Object... cells) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escapeCsvCell(cells[i]));
        }
        sb.append('\n');
    }

    private static String formatTime(LocalDateTime time) {
        return time == null ? "" : time.format(CSV_DT_FMT);
    }

    private static String formatCongestionLevel(Integer level) {
        if (level == null) {
            return "畅通";
        }
        return switch (level) {
            case 2 -> "拥堵";
            case 1 -> "缓行";
            default -> "畅通";
        };
    }

    private static String formatSeverity(Integer severity) {
        if (Integer.valueOf(2).equals(severity)) {
            return "严重";
        }
        return "一般";
    }

    private void writeAuditLog(Authentication auth, HttpServletRequest httpReq, String action, String target) {
        if (auth == null || !(auth.getPrincipal() instanceof JwtAuthFilter.LoginUser user)) {
            return;
        }
        String clientIp = httpReq != null ? httpReq.getRemoteAddr() : "unknown";
        if (asyncAuditLogService != null) {
            asyncAuditLogService.recordAsync(user.userId(), action, target, clientIp);
            return;
        }
        if (auditLogMapper != null) {
            SysAuditLog log = new SysAuditLog();
            log.setUserId(user.userId());
            log.setAction(action);
            log.setTarget(target);
            log.setClientIp(clientIp);
            auditLogMapper.insert(log);
        }
    }
}
