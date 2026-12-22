package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.Idempotent;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AsyncAuditLogService;
import com.utfp.traffic.service.TrafficIngestService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

@Tag(name = "3. 监测卡口与 CSV 数据管理", description = "卡口 CRUD、24h 历史流量曲线、CSV 模板下载与批量导入")
@RestController
@RequestMapping("/api/v1")
public class StationController {
    private static final BigDecimal MIN_LON = BigDecimal.valueOf(-180);
    private static final BigDecimal MAX_LON = BigDecimal.valueOf(180);
    private static final BigDecimal MIN_LAT = BigDecimal.valueOf(-90);
    private static final BigDecimal MAX_LAT = BigDecimal.valueOf(90);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int CSV_INSERT_BATCH_SIZE = 200;
    private static final DateTimeFormatter CSV_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final SysAuditLogMapper auditLogMapper;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final AsyncAuditLogService asyncAuditLogService;
    private final TrafficIngestService trafficIngestService;

    public StationController(RoadStationMapper stationMapper,
                             TrafficRecordMapper recordMapper,
                             CongestionAlertMapper alertMapper,
                             SysAuditLogMapper auditLogMapper,
                             CacheAndLockService cacheAndLockService,
                             AlertEventBus alertEventBus) {
        this(stationMapper, recordMapper, alertMapper, auditLogMapper, cacheAndLockService, alertEventBus, null, null);
    }

    @Autowired
    public StationController(RoadStationMapper stationMapper,
                             TrafficRecordMapper recordMapper,
                             CongestionAlertMapper alertMapper,
                             SysAuditLogMapper auditLogMapper,
                             CacheAndLockService cacheAndLockService,
                             AlertEventBus alertEventBus,
                             AsyncAuditLogService asyncAuditLogService,
                             TrafficIngestService trafficIngestService) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
        this.auditLogMapper = auditLogMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.asyncAuditLogService = asyncAuditLogService;
        this.trafficIngestService = trafficIngestService;
    }

    @GetMapping("/stations")
    public ApiResponse<?> list(@RequestParam(required = false) String keyword,
                               @RequestParam(required = false) Integer page,
                               @RequestParam(required = false) Integer size) {
        LambdaQueryWrapper<RoadStation> qw = buildStationQuery(keyword);
        if (page == null && size == null) {
            qw.orderByAsc(RoadStation::getId);
            return ApiResponse.ok(stationMapper.selectList(qw));
        }

        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null) ? 10 : Math.min(Math.max(size, 1), 100);
        int offset = (safePage - 1) * safeSize;

        Long totalObj = stationMapper.selectCount(buildStationQuery(keyword));
        long total = totalObj != null ? totalObj : 0L;
        List<RoadStation> records = stationMapper.selectList(
                qw.orderByAsc(RoadStation::getId).last("LIMIT " + offset + ", " + safeSize));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", records);
        result.put("total", total);
        result.put("page", safePage);
        result.put("size", safeSize);
        return ApiResponse.ok(result);
    }

    private LambdaQueryWrapper<RoadStation> buildStationQuery(String keyword) {
        LambdaQueryWrapper<RoadStation> qw = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            qw.and(w -> w.like(RoadStation::getStationName, keyword)
                    .or().like(RoadStation::getDistrict, keyword)
                    .or().like(RoadStation::getStationCode, keyword));
        }
        return qw;
    }

    @PostMapping("/stations")
    @PreAuthorize("hasRole('ADMIN')")
    @Idempotent(ttlSeconds = 10, message = "请勿重复创建卡口")
    @AuditLog(
            action = "CREATE_STATION",
            target = "'新增卡口 #' + #result.data?.id + ' ' + #result.data?.stationName + '（' + #result.data?.stationCode + '）'"
    )
    public ApiResponse<RoadStation> create(@RequestBody RoadStation station,
                                           Authentication auth,
                                           HttpServletRequest httpReq) {
        if (station.getStationCode() == null || station.getStationCode().isBlank()) {
            station.setStationCode(generateUniqueCode());
        } else {
            station.setStationCode(station.getStationCode().trim());
        }
        if (station.getFlowThreshold() == null) station.setFlowThreshold(1200);
        if (station.getSpeedThreshold() == null) station.setSpeedThreshold(BigDecimal.valueOf(25.0));

        validateStation(station, null);
        station.setStationName(station.getStationName().trim());
        station.setDistrict(station.getDistrict().trim());
        if (station.getStatus() == null) station.setStatus(1);

        stationMapper.insert(station);
        invalidateIngestStationCache();
        evictDashboardCache();
        return ApiResponse.ok(station);
    }

    @PutMapping("/stations/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(
            action = "UPDATE_STATION",
            target = "'更新卡口 #' + #id + ' ' + #result.data?.stationName + '（' + #result.data?.stationCode + '）'"
    )
    public ApiResponse<RoadStation> update(@PathVariable Long id,
                                           @RequestBody RoadStation body,
                                           Authentication auth,
                                           HttpServletRequest httpReq) {
        RoadStation existing = stationMapper.selectById(id);
        if (existing == null) return ApiResponse.fail(404, "卡口不存在");

        // 保留未提交字段，避免局部更新误清空原值
        if (body.getStationCode() != null) existing.setStationCode(body.getStationCode().trim());
        if (body.getStationName() != null) existing.setStationName(body.getStationName().trim());
        if (body.getDistrict() != null) existing.setDistrict(body.getDistrict().trim());
        if (body.getLongitude() != null) existing.setLongitude(body.getLongitude());
        if (body.getLatitude() != null) existing.setLatitude(body.getLatitude());
        if (body.getFlowThreshold() != null) existing.setFlowThreshold(body.getFlowThreshold());
        if (body.getSpeedThreshold() != null) existing.setSpeedThreshold(body.getSpeedThreshold());
        if (body.getStatus() != null) existing.setStatus(body.getStatus());

        validateStation(existing, id);
        stationMapper.updateById(existing);
        invalidateIngestStationCache();
        evictDashboardCache();

        RoadStation updated = stationMapper.selectById(id);
        return ApiResponse.ok(updated);
    }

    @DeleteMapping("/stations/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Void> delete(@PathVariable Long id,
                                    Authentication auth,
                                    HttpServletRequest httpReq) {
        RoadStation existing = stationMapper.selectById(id);
        if (existing == null) return ApiResponse.fail(404, "卡口不存在");

        stationMapper.deleteById(id);
        invalidateIngestStationCache();
        evictDashboardCache();
        writeAuditLog(auth, httpReq, "DELETE_STATION",
                String.format("删除卡口 #%d %s（%s）", id, existing.getStationName(), existing.getStationCode()));
        return ApiResponse.ok(null);
    }

    @GetMapping("/stations/{id}/history")
    public ApiResponse<List<TrafficRecord>> history(@PathVariable Long id,
                                                    @RequestParam(defaultValue = "96") int limit) {
        List<TrafficRecord> rows = recordMapper.selectList(
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, id)
                        .orderByDesc(TrafficRecord::getRecordTime)
                        .last("LIMIT " + Math.min(Math.max(limit, 8), 288)));
        Collections.reverse(rows);
        return ApiResponse.ok(rows);
    }

    @GetMapping("/records/import-template")
    public ResponseEntity<byte[]> downloadImportTemplate() {
        String nowBase = LocalDateTime.now().withSecond(0).withNano(0).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00:00"));
        LocalDateTime base = LocalDateTime.parse(nowBase, CSV_DT_FMT);
        StringBuilder csv = new StringBuilder();
        csv.append("station_code,record_time,flow_count,avg_speed,occupancy\n");
        csv.append(String.format("JN-001,%s,1180,26.5,42.3\n", base.minusMinutes(30).format(CSV_DT_FMT)));
        csv.append(String.format("JN-002,%s,960,34.8,31.5\n", base.minusMinutes(15).format(CSV_DT_FMT)));
        csv.append(String.format("JN-003,%s,1420,19.2,58.6\n", base.format(CSV_DT_FMT)));

        byte[] content = csv.toString().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"traffic_import_template.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(content);
    }

    @PostMapping("/records/import-csv")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(
            action = "IMPORT_CSV",
            target = "'导入 ' + (#file?.originalFilename != null ? #file.originalFilename : 'upload.csv') + '：成功 ' + #result.data['imported'] + ' 条，跳过 ' + #result.data['skipped'] + ' 条，失败 ' + #result.data['failedRows'].size() + ' 条，触发预警 ' + #result.data['alertsCreated'] + ' 条'"
    )
    public ApiResponse<Map<String, Object>> importCsv(@RequestParam("file") MultipartFile file,
                                                      Authentication auth,
                                                      HttpServletRequest httpReq) throws Exception {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("上传文件不能为空");
        Map<String, RoadStation> codeMap = new HashMap<>();
        for (RoadStation s : stationMapper.selectList(null)) {
            codeMap.put(s.getStationCode(), s);
        }

        CsvImportCounters counters = new CsvImportCounters();
        Set<Long> alertedStationsInBatch = new HashSet<>();
        Set<CsvRecordKey> seenKeysInFile = new HashSet<>();
        List<Map<String, Object>> failedRows = new ArrayList<>();
        List<CsvCandidate> pendingBatch = new ArrayList<>(CSV_INSERT_BATCH_SIZE);

        try (BufferedReader br = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            String header = br.readLine();
            if (header == null || header.isBlank()) throw new IllegalArgumentException("CSV 文件为空");
            String line;
            int lineNo = 1;
            while ((line = br.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) continue;
                String raw = line.replace("\uFEFF", "").trim();
                try {
                    String[] cols = raw.split(",", -1);
                    if (cols.length < 4) {
                        failedRows.add(failedRow(lineNo, "列数不足（至少需要 station_code,record_time,flow_count,avg_speed）", raw));
                        continue;
                    }
                    String code = cols[0].trim();
                    RoadStation st = codeMap.get(code);
                    if (st == null) {
                        failedRows.add(failedRow(lineNo, "未知卡口编码: " + code, raw));
                        continue;
                    }

                    LocalDateTime time;
                    try {
                        time = LocalDateTime.parse(cols[1].trim(), CSV_DT_FMT);
                    } catch (DateTimeParseException e) {
                        failedRows.add(failedRow(lineNo, "时间格式错误（需 yyyy-MM-dd HH:mm:ss）", raw));
                        continue;
                    }

                    int flow;
                    try {
                        flow = Integer.parseInt(cols[2].trim());
                    } catch (NumberFormatException e) {
                        failedRows.add(failedRow(lineNo, "车流量不是有效整数: " + cols[2].trim(), raw));
                        continue;
                    }
                    if (flow < 0) {
                        failedRows.add(failedRow(lineNo, "车流量不能为负数", raw));
                        continue;
                    }

                    BigDecimal speed;
                    try {
                        speed = new BigDecimal(cols[3].trim());
                    } catch (NumberFormatException e) {
                        failedRows.add(failedRow(lineNo, "平均车速不是有效数字: " + cols[3].trim(), raw));
                        continue;
                    }
                    if (speed.compareTo(BigDecimal.ZERO) < 0) {
                        failedRows.add(failedRow(lineNo, "平均车速不能为负数", raw));
                        continue;
                    }

                    BigDecimal occ = BigDecimal.ZERO;
                    if (cols.length >= 5 && !cols[4].trim().isEmpty()) {
                        try {
                            occ = new BigDecimal(cols[4].trim());
                        } catch (NumberFormatException e) {
                            failedRows.add(failedRow(lineNo, "占有率不是有效数字: " + cols[4].trim(), raw));
                            continue;
                        }
                        if (occ.compareTo(BigDecimal.ZERO) < 0 || occ.compareTo(HUNDRED) > 0) {
                            failedRows.add(failedRow(lineNo, "占有率必须在 0～100 之间", raw));
                            continue;
                        }
                    }

                    int threshold = st.getFlowThreshold() != null ? st.getFlowThreshold() : 1200;
                    BigDecimal speedThreshold = st.getSpeedThreshold() != null
                            ? st.getSpeedThreshold()
                            : BigDecimal.valueOf(25.0);
                    int level = evaluateCongestionLevel(flow, speed, threshold, speedThreshold);

                    CsvRecordKey key = new CsvRecordKey(st.getId(), time);
                    // 同文件内重复的 (stationId, recordTime) 直接跳过，严格保留首条语义
                    if (!seenKeysInFile.add(key)) {
                        counters.skipped++;
                        continue;
                    }

                    TrafficRecord rec = new TrafficRecord();
                    rec.setStationId(st.getId());
                    rec.setRecordTime(time);
                    rec.setFlowCount(flow);
                    rec.setAvgSpeed(speed);
                    rec.setOccupancy(occ);
                    rec.setCongestionLevel(level);

                    pendingBatch.add(new CsvCandidate(key, rec, st, flow, speed, threshold, speedThreshold, lineNo, raw));
                    if (pendingBatch.size() >= CSV_INSERT_BATCH_SIZE) {
                        flushCsvBatch(pendingBatch, counters, alertedStationsInBatch, failedRows);
                        pendingBatch.clear();
                    }
                } catch (Exception ex) {
                    failedRows.add(failedRow(lineNo, "解析或入库异常: " + ex.getMessage(), raw));
                }
            }
            if (!pendingBatch.isEmpty()) {
                flushCsvBatch(pendingBatch, counters, alertedStationsInBatch, failedRows);
                pendingBatch.clear();
            }
        }

        if (counters.imported > 0 || counters.alertsCreated > 0) {
            evictDashboardCache();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("imported", counters.imported);
        result.put("skipped", counters.skipped);
        result.put("alertsCreated", counters.alertsCreated);
        result.put("alertsSkippedDuplicate", counters.alertsSkippedDuplicate);
        result.put("failedRows", failedRows);
        return ApiResponse.ok(result);
    }

    /**
     * R4: 严格使用 INSERT IGNORE 分批入库（200 条/批，绝不使用 upsertBatch），
     * 100% 保留跳过重复行与仅对新增拥堵记录生成预警的语义。
     */
    private void flushCsvBatch(List<CsvCandidate> candidates,
                               CsvImportCounters counters,
                               Set<Long> alertedStationsInBatch,
                               List<Map<String, Object>> failedRows) {
        if (candidates.isEmpty()) {
            return;
        }

        List<CsvCandidate> congestedCandidates = new ArrayList<>();
        List<TrafficRecord> records = new ArrayList<>(candidates.size());
        for (CsvCandidate c : candidates) {
            records.add(c.record());
            if (c.record().getCongestionLevel() != null && c.record().getCongestionLevel() == 2) {
                congestedCandidates.add(c);
            }
        }

        Set<CsvRecordKey> preExistingCongested = congestedCandidates.isEmpty()
                ? Collections.emptySet()
                : findExistingKeys(congestedCandidates);

        try {
            int inserted = recordMapper.insertIgnoreBatch(records);
            int safeInserted = Math.max(0, Math.min(inserted, candidates.size()));
            counters.imported += safeInserted;
            counters.skipped += (candidates.size() - safeInserted);

            if (safeInserted > 0 && !congestedCandidates.isEmpty()) {
                for (CsvCandidate c : congestedCandidates) {
                    if (!preExistingCongested.contains(c.key())) {
                        maybeCreateCsvCongestionAlert(c, counters, alertedStationsInBatch);
                    }
                }
            }
        } catch (Exception batchEx) {
            // 批量异常时逐条降级，确保单条坏数据不影响同批其他有效记录
            for (CsvCandidate c : candidates) {
                try {
                    int singleInserted = recordMapper.insertIgnoreBatch(Collections.singletonList(c.record()));
                    if (singleInserted > 0) {
                        counters.imported++;
                        if (c.record().getCongestionLevel() != null && c.record().getCongestionLevel() == 2) {
                            maybeCreateCsvCongestionAlert(c, counters, alertedStationsInBatch);
                        }
                    } else {
                        counters.skipped++;
                    }
                } catch (Exception singleEx) {
                    failedRows.add(failedRow(c.lineNo(), "解析或入库异常: " + singleEx.getMessage(), c.raw()));
                }
            }
        }
    }

    private Set<CsvRecordKey> findExistingKeys(List<CsvCandidate> congestedCandidates) {
        Map<Long, Set<LocalDateTime>> timesByStation = new LinkedHashMap<>();
        for (CsvCandidate c : congestedCandidates) {
            timesByStation.computeIfAbsent(c.key().stationId(), k -> new LinkedHashSet<>()).add(c.key().recordTime());
        }
        LambdaQueryWrapper<TrafficRecord> qw = new LambdaQueryWrapper<TrafficRecord>()
                .select(TrafficRecord::getStationId, TrafficRecord::getRecordTime);
        boolean first = true;
        for (Map.Entry<Long, Set<LocalDateTime>> entry : timesByStation.entrySet()) {
            if (!first) {
                qw.or();
            }
            first = false;
            Long stationId = entry.getKey();
            Set<LocalDateTime> times = entry.getValue();
            qw.and(w -> w.eq(TrafficRecord::getStationId, stationId).in(TrafficRecord::getRecordTime, times));
        }

        List<TrafficRecord> existing = recordMapper.selectList(qw);
        if (existing == null || existing.isEmpty()) {
            return Collections.emptySet();
        }
        Set<CsvRecordKey> keys = new HashSet<>(existing.size() * 2);
        for (TrafficRecord rec : existing) {
            if (rec != null && rec.getStationId() != null && rec.getRecordTime() != null) {
                keys.add(new CsvRecordKey(rec.getStationId(), rec.getRecordTime()));
            }
        }
        return keys;
    }

    private void maybeCreateCsvCongestionAlert(CsvCandidate c,
                                               CsvImportCounters counters,
                                               Set<Long> alertedStationsInBatch) {
        RoadStation st = c.station();
        boolean hasPendingRealtime = alertedStationsInBatch.contains(st.getId())
                || alertMapper.selectCount(new LambdaQueryWrapper<CongestionAlert>()
                        .eq(CongestionAlert::getStationId, st.getId())
                        .eq(CongestionAlert::getAlertType, "REALTIME")
                        .eq(CongestionAlert::getStatus, 0)) > 0;
        if (hasPendingRealtime) {
            alertedStationsInBatch.add(st.getId());
            counters.alertsSkippedDuplicate++;
        } else {
            CongestionAlert alert = new CongestionAlert();
            alert.setStationId(st.getId());
            alert.setAlertType("REALTIME");
            alert.setSeverity(2);
            alert.setMessage(String.format("CSV 导入触发实时拥堵预警：%s 流量 %d 辆/h（阈值 %d），车速 %.1f km/h（阈值 %.1f km/h）。",
                    st.getStationName(), c.flow(), c.threshold(), c.speed().doubleValue(), c.speedThreshold().doubleValue()));
            alert.setStatus(0);
            alertMapper.insert(alert);
            counters.alertsCreated++;
            alertedStationsInBatch.add(st.getId());
            alertEventBus.publishAlertEvent("ALERT_CREATED", alert.getId(), st.getId(), st.getStationName(), alert.getMessage());
        }
    }

    public static int evaluateCongestionLevel(int flow, BigDecimal speed, int flowThreshold, BigDecimal speedThreshold) {
        int safeFlowThreshold = flowThreshold > 0 ? flowThreshold : 1200;
        BigDecimal safeSpeedThreshold = (speedThreshold != null && speedThreshold.compareTo(BigDecimal.ZERO) > 0)
                ? speedThreshold
                : BigDecimal.valueOf(25.0);
        if (flow >= safeFlowThreshold || (speed != null && speed.compareTo(safeSpeedThreshold) <= 0)) {
            return 2;
        }
        if (flow >= safeFlowThreshold * 0.8
                || (speed != null && speed.compareTo(safeSpeedThreshold.multiply(BigDecimal.valueOf(1.25))) <= 0)) {
            return 1;
        }
        return 0;
    }

    private void validateStation(RoadStation st, Long excludeId) {
        if (st.getStationCode() == null || st.getStationCode().isBlank()) {
            throw new IllegalArgumentException("卡口编码不能为空");
        }
        if (st.getStationName() == null || st.getStationName().isBlank()) {
            throw new IllegalArgumentException("卡口名称不能为空");
        }
        if (st.getDistrict() == null || st.getDistrict().isBlank()) {
            throw new IllegalArgumentException("所属行政区不能为空");
        }
        if (st.getLongitude() == null
                || st.getLongitude().compareTo(MIN_LON) < 0
                || st.getLongitude().compareTo(MAX_LON) > 0) {
            throw new IllegalArgumentException("经度必须在 -180 到 180 之间");
        }
        if (st.getLatitude() == null
                || st.getLatitude().compareTo(MIN_LAT) < 0
                || st.getLatitude().compareTo(MAX_LAT) > 0) {
            throw new IllegalArgumentException("纬度必须在 -90 到 90 之间");
        }
        if (st.getFlowThreshold() == null || st.getFlowThreshold() <= 0) {
            throw new IllegalArgumentException("流量警戒阈值必须大于 0");
        }
        if (st.getSpeedThreshold() == null || st.getSpeedThreshold().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("车速警戒阈值必须大于 0");
        }

        LambdaQueryWrapper<RoadStation> dupQw = new LambdaQueryWrapper<RoadStation>()
                .eq(RoadStation::getStationCode, st.getStationCode());
        if (excludeId != null) {
            dupQw.ne(RoadStation::getId, excludeId);
        }
        if (stationMapper.selectCount(dupQw) > 0) {
            throw new IllegalArgumentException("卡口编码已存在: " + st.getStationCode());
        }
    }

    private String generateUniqueCode() {
        long seq = stationMapper.selectCount(null) + 1;
        while (seq < 10_000) {
            String candidate = "JN-" + String.format("%03d", seq);
            Long exists = stationMapper.selectCount(
                    new LambdaQueryWrapper<RoadStation>().eq(RoadStation::getStationCode, candidate));
            if (exists == null || exists == 0) {
                return candidate;
            }
            seq++;
        }
        return "JN-" + System.currentTimeMillis();
    }

    private Map<String, Object> failedRow(int line, String reason, String raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("line", line);
        row.put("reason", reason);
        row.put("raw", raw);
        return row;
    }

    private void evictDashboardCache() {
        cacheAndLockService.evictCache(DashboardController.CACHE_KEY_SUMMARY, DashboardController.CACHE_KEY_MAP_STATIONS, DashboardController.CACHE_KEY_DISTRICT_RANKING);
    }

    private void invalidateIngestStationCache() {
        if (trafficIngestService != null) {
            trafficIngestService.invalidateStationCache();
        }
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
        SysAuditLog log = new SysAuditLog();
        log.setUserId(user.userId());
        log.setAction(action);
        log.setTarget(target);
        log.setClientIp(clientIp);
        auditLogMapper.insert(log);
    }

    private record CsvRecordKey(Long stationId, LocalDateTime recordTime) {}

    private record CsvCandidate(CsvRecordKey key,
                                TrafficRecord record,
                                RoadStation station,
                                int flow,
                                BigDecimal speed,
                                int threshold,
                                BigDecimal speedThreshold,
                                int lineNo,
                                String raw) {}

    private static final class CsvImportCounters {
        int imported = 0;
        int skipped = 0;
        int alertsCreated = 0;
        int alertsSkippedDuplicate = 0;
    }
}
