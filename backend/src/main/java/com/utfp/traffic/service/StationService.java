package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.dto.station.StationCreateRequest;
import com.utfp.traffic.dto.station.StationUpdateRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.station.CsvFailedRowVO;
import com.utfp.traffic.vo.station.CsvImportResultVO;
import com.utfp.traffic.vo.station.StationHistoryRecordVO;
import com.utfp.traffic.vo.station.StationVO;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 卡口与 CSV 历史数据导入领域服务。
 */
@Service
public class StationService {
    private static final BigDecimal MIN_LON = BigDecimal.valueOf(-180);
    private static final BigDecimal MAX_LON = BigDecimal.valueOf(180);
    private static final BigDecimal MIN_LAT = BigDecimal.valueOf(-90);
    private static final BigDecimal MAX_LAT = BigDecimal.valueOf(90);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int DEFAULT_FLOW_THRESHOLD = 1200;
    private static final BigDecimal DEFAULT_SPEED_THRESHOLD = BigDecimal.valueOf(25.0);
    private static final int CSV_INSERT_BATCH_SIZE = 200;
    private static final DateTimeFormatter CSV_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TEMPLATE_HOUR_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00:00");
    private static final CSVFormat CSV_IMPORT_FORMAT = CSVFormat.DEFAULT.builder()
            .setIgnoreEmptyLines(true)
            .setTrim(true)
            .get();
    private static final CSVFormat CSV_TEMPLATE_FORMAT = CSVFormat.DEFAULT.builder()
            .setRecordSeparator("\n")
            .get();

    private final RoadStationMapper stationMapper;
    private final TrafficRecordMapper recordMapper;
    private final CongestionAlertMapper alertMapper;
    private final CacheAndLockService cacheAndLockService;
    private final AlertEventBus alertEventBus;
    private final TrafficIngestService trafficIngestService;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public StationService(RoadStationMapper stationMapper,
                          TrafficRecordMapper recordMapper,
                          CongestionAlertMapper alertMapper,
                          CacheAndLockService cacheAndLockService,
                          AlertEventBus alertEventBus,
                          @Autowired(required = false) TrafficIngestService trafficIngestService,
                          @Autowired(required = false) TransactionTemplate transactionTemplate) {
        this.stationMapper = stationMapper;
        this.recordMapper = recordMapper;
        this.alertMapper = alertMapper;
        this.cacheAndLockService = cacheAndLockService;
        this.alertEventBus = alertEventBus;
        this.trafficIngestService = trafficIngestService;
        this.transactionTemplate = transactionTemplate;
    }

    public List<StationVO> listAllStations(String keyword) {
        LambdaQueryWrapper<RoadStation> qw = buildStationQuery(keyword).orderByAsc(RoadStation::getId);
        List<RoadStation> stations = stationMapper.selectList(qw);
        if (stations == null || stations.isEmpty()) {
            return Collections.emptyList();
        }
        List<StationVO> result = new ArrayList<>(stations.size());
        for (RoadStation st : stations) {
            result.add(StationVO.from(st));
        }
        return result;
    }

    public PageResult<StationVO> listStationsPage(String keyword, Integer page, Integer size) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null) ? 10 : Math.min(Math.max(size, 1), 100);
        LambdaQueryWrapper<RoadStation> qw = buildStationQuery(keyword).orderByAsc(RoadStation::getId);
        IPage<RoadStation> pageData = stationMapper.selectPage(Page.of(safePage, safeSize), qw);
        if (pageData == null) {
            return PageResult.of(Collections.emptyList(), 0L, safePage, safeSize);
        }
        return PageResult.from(pageData, StationVO::from);
    }

    @Transactional(rollbackFor = Exception.class)
    public StationVO createStation(StationCreateRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        RoadStation station = new RoadStation();
        if (req.stationCode() == null || req.stationCode().isBlank()) {
            station.setStationCode(generateUniqueCode());
        } else {
            station.setStationCode(req.stationCode().trim());
        }
        station.setStationName(req.stationName());
        station.setDistrict(req.district());
        station.setLongitude(req.longitude());
        station.setLatitude(req.latitude());
        station.setFlowThreshold(req.flowThreshold() != null ? req.flowThreshold() : DEFAULT_FLOW_THRESHOLD);
        station.setSpeedThreshold(req.speedThreshold() != null ? req.speedThreshold() : DEFAULT_SPEED_THRESHOLD);
        station.setStatus(req.status() != null ? req.status() : 1);

        validateStation(station, null);
        station.setStationName(station.getStationName().trim());
        station.setDistrict(station.getDistrict().trim());

        stationMapper.insert(station);
        runAfterCommit(this::evictStationCaches);
        return StationVO.from(station);
    }

    @Transactional(rollbackFor = Exception.class)
    public Optional<StationVO> updateStation(Long id, StationUpdateRequest body) {
        RoadStation existing = stationMapper.selectById(id);
        if (existing == null) {
            return Optional.empty();
        }
        if (body != null) {
            // 保留未提交字段，避免局部更新误清空原值
            if (body.stationCode() != null) existing.setStationCode(body.stationCode().trim());
            if (body.stationName() != null) existing.setStationName(body.stationName().trim());
            if (body.district() != null) existing.setDistrict(body.district().trim());
            if (body.longitude() != null) existing.setLongitude(body.longitude());
            if (body.latitude() != null) existing.setLatitude(body.latitude());
            if (body.flowThreshold() != null) existing.setFlowThreshold(body.flowThreshold());
            if (body.speedThreshold() != null) existing.setSpeedThreshold(body.speedThreshold());
            if (body.status() != null) existing.setStatus(body.status());
        }

        validateStation(existing, id);
        stationMapper.updateById(existing);
        runAfterCommit(this::evictStationCaches);

        RoadStation updated = stationMapper.selectById(id);
        return Optional.of(StationVO.from(updated != null ? updated : existing));
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean deleteStation(Long id) {
        RoadStation existing = stationMapper.selectById(id);
        if (existing == null) {
            return false;
        }
        stationMapper.deleteById(id);
        runAfterCommit(this::evictStationCaches);
        return true;
    }

    public List<StationHistoryRecordVO> getStationHistory(Long stationId, int limit) {
        int safeLimit = Math.min(Math.max(limit, 8), 288);
        IPage<TrafficRecord> pageData = recordMapper.selectPage(
                Page.of(1, safeLimit, false),
                new LambdaQueryWrapper<TrafficRecord>()
                        .eq(TrafficRecord::getStationId, stationId)
                        .orderByDesc(TrafficRecord::getRecordTime)
        );
        List<TrafficRecord> rows = (pageData != null && pageData.getRecords() != null)
                ? new ArrayList<>(pageData.getRecords())
                : new ArrayList<>();
        Collections.reverse(rows);
        List<StationHistoryRecordVO> result = new ArrayList<>(rows.size());
        for (TrafficRecord row : rows) {
            result.add(StationHistoryRecordVO.from(row));
        }
        return result;
    }

    public byte[] buildImportTemplateCsv() throws IOException {
        String nowBase = LocalDateTime.now().withSecond(0).withNano(0).format(TEMPLATE_HOUR_FMT);
        LocalDateTime base = LocalDateTime.parse(nowBase, CSV_DT_FMT);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        try (OutputStreamWriter writer = new OutputStreamWriter(baos, StandardCharsets.UTF_8);
             CSVPrinter printer = new CSVPrinter(writer, CSV_TEMPLATE_FORMAT)) {
            printer.printRecord("station_code", "record_time", "flow_count", "avg_speed", "occupancy");
            printer.printRecord("JN-001", base.minusMinutes(30).format(CSV_DT_FMT), 1180, "26.5", "42.3");
            printer.printRecord("JN-002", base.minusMinutes(15).format(CSV_DT_FMT), 960, "34.8", "31.5");
            printer.printRecord("JN-003", base.format(CSV_DT_FMT), 1420, "19.2", "58.6");
            printer.flush();
        }
        return baos.toByteArray();
    }

    /**
     * 使用 Apache Commons CSV 解析 RFC 4180 CSV 并分批入库（事务边界控制在批次写库层，缓存驱逐置于事务外）。
     */
    public CsvImportResultVO importCsv(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        Map<String, RoadStation> codeMap = new HashMap<>();
        List<RoadStation> stations = stationMapper.selectList(null);
        if (stations != null) {
            for (RoadStation s : stations) {
                if (s != null && s.getStationCode() != null) {
                    codeMap.put(s.getStationCode(), s);
                }
            }
        }

        CsvImportCounters counters = new CsvImportCounters();
        Set<Long> alertedStationsInBatch = new HashSet<>();
        Set<CsvRecordKey> seenKeysInFile = new HashSet<>();
        List<CsvFailedRowVO> failedRows = new ArrayList<>();
        List<CsvCandidate> pendingBatch = new ArrayList<>(CSV_INSERT_BATCH_SIZE);

        try (Reader reader = openBomStrippedReader(file.getInputStream());
             CSVParser parser = CSV_IMPORT_FORMAT.parse(reader)) {
            Iterator<CSVRecord> iterator = parser.iterator();
            if (!iterator.hasNext()) {
                throw new IllegalArgumentException("CSV 文件为空");
            }
            CSVRecord headerRecord = iterator.next();
            if (isBlankRecord(headerRecord)) {
                throw new IllegalArgumentException("CSV 文件为空");
            }

            while (true) {
                CSVRecord record;
                try {
                    if (!iterator.hasNext()) {
                        break;
                    }
                    record = iterator.next();
                } catch (UncheckedIOException parseEx) {
                    int errorLine = Math.max(2, (int) parser.getCurrentLineNumber());
                    failedRows.add(CsvFailedRowVO.of(errorLine, "CSV 格式解析异常: " + parseEx.getMessage(), ""));
                    break;
                }

                if (isBlankRecord(record)) {
                    continue;
                }
                int lineNo = Math.toIntExact(record.getRecordNumber());
                String raw = formatRawRecord(record);
                try {
                    if (record.size() < 4) {
                        failedRows.add(CsvFailedRowVO.of(
                                lineNo, "列数不足（至少需要 station_code,record_time,flow_count,avg_speed）", raw));
                        continue;
                    }

                    String code = cleanCell(record.get(0));
                    RoadStation st = codeMap.get(code);
                    if (st == null) {
                        failedRows.add(CsvFailedRowVO.of(lineNo, "未知卡口编码: " + code, raw));
                        continue;
                    }

                    LocalDateTime time;
                    try {
                        time = LocalDateTime.parse(cleanCell(record.get(1)), CSV_DT_FMT);
                    } catch (DateTimeParseException e) {
                        failedRows.add(CsvFailedRowVO.of(lineNo, "时间格式错误（需 yyyy-MM-dd HH:mm:ss）", raw));
                        continue;
                    }

                    String flowText = cleanCell(record.get(2));
                    int flow;
                    try {
                        flow = Integer.parseInt(flowText);
                    } catch (NumberFormatException e) {
                        failedRows.add(CsvFailedRowVO.of(lineNo, "车流量不是有效整数: " + flowText, raw));
                        continue;
                    }
                    if (flow < 0) {
                        failedRows.add(CsvFailedRowVO.of(lineNo, "车流量不能为负数", raw));
                        continue;
                    }

                    String speedText = cleanCell(record.get(3));
                    BigDecimal speed;
                    try {
                        speed = new BigDecimal(speedText);
                    } catch (NumberFormatException e) {
                        failedRows.add(CsvFailedRowVO.of(lineNo, "平均车速不是有效数字: " + speedText, raw));
                        continue;
                    }
                    if (speed.compareTo(BigDecimal.ZERO) < 0) {
                        failedRows.add(CsvFailedRowVO.of(lineNo, "平均车速不能为负数", raw));
                        continue;
                    }

                    BigDecimal occ = BigDecimal.ZERO;
                    if (record.size() >= 5) {
                        String occText = cleanCell(record.get(4));
                        if (!occText.isEmpty()) {
                            try {
                                occ = new BigDecimal(occText);
                            } catch (NumberFormatException e) {
                                failedRows.add(CsvFailedRowVO.of(lineNo, "占有率不是有效数字: " + occText, raw));
                                continue;
                            }
                            if (occ.compareTo(BigDecimal.ZERO) < 0 || occ.compareTo(HUNDRED) > 0) {
                                failedRows.add(CsvFailedRowVO.of(lineNo, "占有率必须在 0～100 之间", raw));
                                continue;
                            }
                        }
                    }

                    int threshold = st.getFlowThreshold() != null ? st.getFlowThreshold() : DEFAULT_FLOW_THRESHOLD;
                    BigDecimal speedThreshold = st.getSpeedThreshold() != null
                            ? st.getSpeedThreshold()
                            : DEFAULT_SPEED_THRESHOLD;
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
                    failedRows.add(CsvFailedRowVO.of(lineNo, "解析或入库异常: " + ex.getMessage(), raw));
                }
            }
            if (!pendingBatch.isEmpty()) {
                flushCsvBatch(pendingBatch, counters, alertedStationsInBatch, failedRows);
                pendingBatch.clear();
            }
        }

        // 缓存驱逐严格置于事务外
        if (counters.imported > 0 || counters.alertsCreated > 0) {
            evictDashboardCache();
        }

        return CsvImportResultVO.of(
                counters.imported,
                counters.skipped,
                counters.alertsCreated,
                counters.alertsSkippedDuplicate,
                failedRows
        );
    }

    public static int evaluateCongestionLevel(int flow, BigDecimal speed, int flowThreshold, BigDecimal speedThreshold) {
        int safeFlowThreshold = flowThreshold > 0 ? flowThreshold : DEFAULT_FLOW_THRESHOLD;
        BigDecimal safeSpeedThreshold = (speedThreshold != null && speedThreshold.compareTo(BigDecimal.ZERO) > 0)
                ? speedThreshold
                : DEFAULT_SPEED_THRESHOLD;
        if (flow >= safeFlowThreshold || (speed != null && speed.compareTo(safeSpeedThreshold) <= 0)) {
            return 2;
        }
        if (flow >= safeFlowThreshold * 0.8
                || (speed != null && speed.compareTo(safeSpeedThreshold.multiply(BigDecimal.valueOf(1.25))) <= 0)) {
            return 1;
        }
        return 0;
    }

    /**
     * 严格使用 INSERT IGNORE 分批入库（200 条/批，绝不使用 upsertBatch），
     * 100% 保留跳过重复行与仅对新增拥堵记录生成预警的语义；事务提交后再发布 WebSocket 事件。
     */
    private void flushCsvBatch(List<CsvCandidate> candidates,
                               CsvImportCounters counters,
                               Set<Long> alertedStationsInBatch,
                               List<CsvFailedRowVO> failedRows) {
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

        List<PendingAlertEvent> eventsToPublish = new ArrayList<>();
        try {
            executeInTransaction(() -> {
                int inserted = recordMapper.insertIgnoreBatch(records);
                int safeInserted = Math.max(0, Math.min(inserted, candidates.size()));
                counters.imported += safeInserted;
                counters.skipped += (candidates.size() - safeInserted);

                if (safeInserted > 0 && !congestedCandidates.isEmpty()) {
                    for (CsvCandidate c : congestedCandidates) {
                        if (!preExistingCongested.contains(c.key())) {
                            maybeCreateCsvCongestionAlert(c, counters, alertedStationsInBatch, eventsToPublish);
                        }
                    }
                }
            });
            publishAlertEvents(eventsToPublish);
        } catch (Exception batchEx) {
            // 批量异常时逐条降级，确保单条坏数据不影响同批其他有效记录
            for (CsvCandidate c : candidates) {
                List<PendingAlertEvent> singleEvents = new ArrayList<>();
                try {
                    executeInTransaction(() -> {
                        int singleInserted = recordMapper.insertIgnoreBatch(Collections.singletonList(c.record()));
                        if (singleInserted > 0) {
                            counters.imported++;
                            if (c.record().getCongestionLevel() != null && c.record().getCongestionLevel() == 2) {
                                maybeCreateCsvCongestionAlert(c, counters, alertedStationsInBatch, singleEvents);
                            }
                        } else {
                            counters.skipped++;
                        }
                    });
                    publishAlertEvents(singleEvents);
                } catch (Exception singleEx) {
                    failedRows.add(CsvFailedRowVO.of(c.lineNo(), "解析或入库异常: " + singleEx.getMessage(), c.raw()));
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
                                               Set<Long> alertedStationsInBatch,
                                               List<PendingAlertEvent> eventsToPublish) {
        RoadStation st = c.station();
        Long pendingCount = alertMapper.selectCount(new LambdaQueryWrapper<CongestionAlert>()
                .eq(CongestionAlert::getStationId, st.getId())
                .eq(CongestionAlert::getAlertType, "REALTIME")
                .eq(CongestionAlert::getStatus, 0));
        boolean hasPendingRealtime = alertedStationsInBatch.contains(st.getId())
                || (pendingCount != null && pendingCount > 0);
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
            eventsToPublish.add(new PendingAlertEvent(alert.getId(), st.getId(), st.getStationName(), alert.getMessage()));
        }
    }

    private void publishAlertEvents(List<PendingAlertEvent> events) {
        if (alertEventBus == null || events.isEmpty()) {
            return;
        }
        for (PendingAlertEvent event : events) {
            alertEventBus.publishAlertEvent(
                    "ALERT_CREATED", event.alertId(), event.stationId(), event.stationName(), event.message());
        }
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
        Long dupCount = stationMapper.selectCount(dupQw);
        if (dupCount != null && dupCount > 0) {
            throw new IllegalArgumentException("卡口编码已存在: " + st.getStationCode());
        }
    }

    private String generateUniqueCode() {
        Long countObj = stationMapper.selectCount(null);
        long seq = (countObj != null ? countObj : 0L) + 1;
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

    private Reader openBomStrippedReader(InputStream in) throws IOException {
        PushbackReader reader = new PushbackReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1);
        int first = reader.read();
        if (first != -1 && first != '\uFEFF') {
            reader.unread(first);
        }
        return reader;
    }

    private boolean isBlankRecord(CSVRecord record) {
        if (record == null || record.size() == 0) {
            return true;
        }
        for (int i = 0; i < record.size(); i++) {
            if (!cleanCell(record.get(i)).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private String cleanCell(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\uFEFF", "").trim();
    }

    private String formatRawRecord(CSVRecord record) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < record.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String cell = record.get(i);
            if (cell != null) {
                if (cell.indexOf(',') >= 0 || cell.indexOf('"') >= 0 || cell.indexOf('\n') >= 0 || cell.indexOf('\r') >= 0) {
                    sb.append('"').append(cell.replace("\"", "\"\"")).append('"');
                } else {
                    sb.append(cell);
                }
            }
        }
        return sb.toString();
    }

    private void executeInTransaction(Runnable action) {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void evictStationCaches() {
        if (trafficIngestService != null) {
            trafficIngestService.invalidateStationCache();
        }
        evictDashboardCache();
    }

    private void evictDashboardCache() {
        if (cacheAndLockService != null) {
            cacheAndLockService.evictCache(
                    DashboardController.CACHE_KEY_SUMMARY,
                    DashboardController.CACHE_KEY_MAP_STATIONS,
                    DashboardController.CACHE_KEY_DISTRICT_RANKING
            );
        }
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

    private record PendingAlertEvent(Long alertId, Long stationId, String stationName, String message) {}

    private static final class CsvImportCounters {
        int imported = 0;
        int skipped = 0;
        int alertsCreated = 0;
        int alertsSkippedDuplicate = 0;
    }
}
