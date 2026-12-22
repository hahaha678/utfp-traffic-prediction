package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.controller.StationController;
import com.utfp.traffic.dto.station.StationCreateRequest;
import com.utfp.traffic.dto.station.StationUpdateRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.station.CsvImportResultVO;
import com.utfp.traffic.vo.station.StationHistoryRecordVO;
import com.utfp.traffic.vo.station.StationVO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StationServiceTest {

    private RoadStationMapper stationMapper;
    private TrafficRecordMapper recordMapper;
    private CongestionAlertMapper alertMapper;
    private RecordingCacheAndLockService cacheAndLockService;
    private RecordingAlertEventBus alertEventBus;
    private RecordingTrafficIngestService trafficIngestService;
    private StationService stationService;

    @BeforeAll
    static void initMyBatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                TrafficRecord.class);
    }

    @BeforeEach
    void setUp() {
        stationMapper = mock(RoadStationMapper.class);
        recordMapper = mock(TrafficRecordMapper.class);
        alertMapper = mock(CongestionAlertMapper.class);
        cacheAndLockService = new RecordingCacheAndLockService();
        alertEventBus = new RecordingAlertEventBus(cacheAndLockService);
        trafficIngestService = new RecordingTrafficIngestService(recordMapper, stationMapper, cacheAndLockService);
        stationService = new StationService(
                stationMapper, recordMapper, alertMapper,
                cacheAndLockService, alertEventBus, trafficIngestService, null);
    }

    @Test
    void listStationsPageUsesMyBatisPlusSelectPageAndPageResult() {
        RoadStation s1 = station(1L, "JN-001", "经十路卡口", "历下区");
        Page<RoadStation> mpPage = new Page<>(2, 10);
        mpPage.setTotal(25);
        mpPage.setRecords(List.of(s1));

        when(stationMapper.selectPage(any(), any())).thenReturn(mpPage);

        PageResult<StationVO> result = stationService.listStationsPage("经十路", 2, 10);

        assertEquals(25L, result.total());
        assertEquals(2, result.page());
        assertEquals(10, result.size());
        assertEquals(1, result.records().size());
        assertEquals("JN-001", result.records().get(0).stationCode());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IPage<RoadStation>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(stationMapper).selectPage(pageCaptor.capture(), any());
        assertEquals(2L, pageCaptor.getValue().getCurrent());
        assertEquals(10L, pageCaptor.getValue().getSize());
        assertTrue(pageCaptor.getValue().searchCount());
    }

    @Test
    void getStationHistoryUsesPageWithoutCountAndReversesOrder() {
        TrafficRecord newer = new TrafficRecord();
        newer.setId(2L);
        newer.setStationId(1L);
        newer.setRecordTime(LocalDateTime.of(2026, 3, 15, 9, 0));
        newer.setFlowCount(1100);

        TrafficRecord older = new TrafficRecord();
        older.setId(1L);
        older.setStationId(1L);
        older.setRecordTime(LocalDateTime.of(2026, 3, 15, 8, 45));
        older.setFlowCount(900);

        Page<TrafficRecord> mpPage = Page.of(1, 288, false);
        mpPage.setRecords(List.of(newer, older));
        when(recordMapper.selectPage(any(), any())).thenReturn(mpPage);

        List<StationHistoryRecordVO> history = stationService.getStationHistory(1L, 999);

        assertEquals(2, history.size());
        assertEquals(1L, history.get(0).id());
        assertEquals(2L, history.get(1).id());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IPage<TrafficRecord>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(recordMapper).selectPage(pageCaptor.capture(), any());
        assertEquals(1L, pageCaptor.getValue().getCurrent());
        assertEquals(288L, pageCaptor.getValue().getSize());
        assertFalse(pageCaptor.getValue().searchCount());
    }

    @Test
    void importCsvParsesRfc4180QuotedFieldsEmbeddedCommasAndUtf8Bom() throws Exception {
        RoadStation s1 = station(1L, "JN-001", "经十路卡口", "历下区");
        RoadStation s2 = station(2L, "JN,002", "泉城路,东口", "历下区");
        when(stationMapper.selectList(null)).thenReturn(List.of(s1, s2));
        when(recordMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(recordMapper.insertIgnoreBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        when(alertMapper.selectCount(any())).thenReturn(0L);
        when(alertMapper.insert(any(CongestionAlert.class))).thenAnswer(inv -> {
            CongestionAlert a = inv.getArgument(0);
            a.setId(100L);
            return 1;
        });

        String csv = "\uFEFFstation_code,record_time,flow_count,avg_speed,occupancy,remark\n"
                + "\"JN-001\",\"2026-03-15 08:00:00\",\"1350\",\"20.5\",\"62.4\",\"历下区,经十路\"\"高峰\"\"\"\n"
                + "\"JN,002\",\"2026-03-15 08:15:00\",850,38.0,28.5,\"正常通行,无异常\"\n"
                + "\"JN-001\",\"2026-03-15 08:00:00\",1350,20.5,62.4,\"文件内重复行\"\n"
                + "JN-999,2026-03-15 08:30:00,500,40.0,20.0,\"未知卡口\"\n"
                + "JN-001,2026/03/15,500,40.0,20.0\n"
                + "JN-001,2026-03-15 08:45:00,-10,40.0,20.0\n"
                + "JN-001,2026-03-15 09:00:00,500,40.0,120.5\n"
                + "   \n";

        MockMultipartFile file = new MockMultipartFile(
                "file", "traffic.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));

        CsvImportResultVO result = stationService.importCsv(file);

        assertEquals(2, result.imported());
        assertEquals(1, result.skipped());
        assertEquals(1, result.alertsCreated());
        assertEquals(0, result.alertsSkippedDuplicate());
        assertEquals(4, result.failedRows().size());
        assertTrue(result.failedRows().get(0).reason().contains("未知卡口编码: JN-999"));
        assertTrue(result.failedRows().get(1).reason().contains("时间格式错误"));
        assertTrue(result.failedRows().get(2).reason().contains("车流量不能为负数"));
        assertTrue(result.failedRows().get(3).reason().contains("占有率必须在 0～100 之间"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TrafficRecord>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(recordMapper).insertIgnoreBatch(batchCaptor.capture());
        assertEquals(2, batchCaptor.getValue().size());
        assertEquals(1L, batchCaptor.getValue().get(0).getStationId());
        assertEquals(2, batchCaptor.getValue().get(0).getCongestionLevel());
        assertEquals(2L, batchCaptor.getValue().get(1).getStationId());
        assertEquals(0, batchCaptor.getValue().get(1).getCongestionLevel());

        assertEquals(1, alertEventBus.publishedEvents.size());
        assertEquals("ALERT_CREATED", alertEventBus.publishedEvents.get(0).eventType());
        assertEquals(100L, alertEventBus.publishedEvents.get(0).alertId());
        assertEquals(1L, alertEventBus.publishedEvents.get(0).stationId());
        assertEquals(List.of(
                DashboardController.CACHE_KEY_SUMMARY,
                DashboardController.CACHE_KEY_MAP_STATIONS,
                DashboardController.CACHE_KEY_DISTRICT_RANKING
        ), cacheAndLockService.evictedKeys);
    }

    @Test
    void importCsvRejectsEmptyOrBomOnlyFile() {
        MockMultipartFile bomOnly = new MockMultipartFile(
                "file", "empty.csv", "text/csv", "\uFEFF".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> stationService.importCsv(bomOnly));
    }

    @Test
    void createUpdateAndDeleteStationEvictCaches() {
        when(stationMapper.selectCount(any())).thenReturn(0L);
        when(stationMapper.insert(any(RoadStation.class))).thenAnswer(inv -> {
            RoadStation st = inv.getArgument(0);
            st.setId(11L);
            return 1;
        });

        StationVO created = stationService.createStation(new StationCreateRequest(
                " JN-011 ", " 历山路卡口 ", " 历下区 ",
                new BigDecimal("117.03"), new BigDecimal("36.66"), null, null, null));
        assertEquals(11L, created.id());
        assertEquals("JN-011", created.stationCode());
        assertEquals("历山路卡口", created.stationName());
        assertEquals(1200, created.flowThreshold());
        assertEquals(1, created.status());

        RoadStation existing = station(11L, "JN-011", "历山路卡口", "历下区");
        when(stationMapper.selectById(11L)).thenReturn(existing);
        Optional<StationVO> updated = stationService.updateStation(11L, new StationUpdateRequest(
                null, "历山路新卡口", null, null, null, 1500, null, null));
        assertTrue(updated.isPresent());
        assertEquals("历山路新卡口", updated.get().stationName());
        assertEquals(1500, updated.get().flowThreshold());

        assertTrue(stationService.deleteStation(11L));
        verify(stationMapper).deleteById(11L);
        assertEquals(3, trafficIngestService.invalidations);
        assertEquals(9, cacheAndLockService.evictedKeys.size());

        when(stationMapper.selectById(999L)).thenReturn(null);
        assertFalse(stationService.deleteStation(999L));
        verify(stationMapper, never()).deleteById(999L);
    }

    @Test
    void downloadImportTemplateReturnsExpectedHeadersAndRows() throws Exception {
        StationController controller = new StationController(stationService);
        ResponseEntity<byte[]> resp = controller.downloadImportTemplate();
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("attachment; filename=\"traffic_import_template.csv\"",
                resp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
        String content = new String(resp.getBody(), StandardCharsets.UTF_8);
        String[] lines = content.trim().split("\n");
        assertEquals(4, lines.length);
        assertEquals("station_code,record_time,flow_count,avg_speed,occupancy", lines[0]);
        assertTrue(lines[1].startsWith("JN-001,"));
        assertTrue(lines[2].startsWith("JN-002,"));
        assertTrue(lines[3].startsWith("JN-003,"));
    }

    @Test
    void controllerAuditLogSpelEvaluatesCleanlyWithJavaRecordsAndSingleConstructor() throws Exception {
        assertEquals(1, StationController.class.getConstructors().length);

        SpelExpressionParser parser = new SpelExpressionParser();

        Method createMethod = StationController.class.getMethod("create", StationCreateRequest.class);
        AuditLog createAudit = createMethod.getAnnotation(AuditLog.class);
        assertNotNull(createAudit);
        StandardEvaluationContext createCtx = new StandardEvaluationContext();
        createCtx.setVariable("result", ApiResponse.ok(new StationVO(
                5L, "JN-005", "经十路东", "历下区",
                BigDecimal.valueOf(117.1), BigDecimal.valueOf(36.6), 1200, BigDecimal.valueOf(25.0), 1, null)));
        assertEquals("新增卡口 #5 经十路东（JN-005）",
                parser.parseExpression(createAudit.target()).getValue(createCtx, String.class));

        Method deleteMethod = StationController.class.getMethod("delete", Long.class);
        AuditLog deleteAudit = deleteMethod.getAnnotation(AuditLog.class);
        assertNotNull(deleteAudit);
        assertEquals("DELETE_STATION", deleteAudit.action());
        StandardEvaluationContext deleteCtx = new StandardEvaluationContext();
        deleteCtx.setVariable("id", 5L);
        assertEquals("删除卡口 #5",
                parser.parseExpression(deleteAudit.target()).getValue(deleteCtx, String.class));

        Method importMethod = StationController.class.getMethod("importCsv", MultipartFile.class);
        AuditLog importAudit = importMethod.getAnnotation(AuditLog.class);
        assertNotNull(importAudit);
        StandardEvaluationContext importCtx = new StandardEvaluationContext();
        importCtx.setVariable("file", new MockMultipartFile("file", "batch.csv", "text/csv", new byte[0]));
        importCtx.setVariable("result", ApiResponse.ok(CsvImportResultVO.of(10, 2, 1, 0, Collections.emptyList())));
        assertEquals("导入 batch.csv：成功 10 条，跳过 2 条，失败 0 条，触发预警 1 条",
                parser.parseExpression(importAudit.target()).getValue(importCtx, String.class));
    }

    private static RoadStation station(Long id, String code, String name, String district) {
        RoadStation s = new RoadStation();
        s.setId(id);
        s.setStationCode(code);
        s.setStationName(name);
        s.setDistrict(district);
        s.setLongitude(new BigDecimal("117.02"));
        s.setLatitude(new BigDecimal("36.65"));
        s.setFlowThreshold(1200);
        s.setSpeedThreshold(BigDecimal.valueOf(25.0));
        s.setStatus(1);
        return s;
    }

    private static final class RecordingCacheAndLockService extends CacheAndLockService {
        final List<String> evictedKeys = new ArrayList<>();

        RecordingCacheAndLockService() {
            super(null, false);
        }

        @Override
        public void evictCache(String... keys) {
            if (keys != null) {
                evictedKeys.addAll(Arrays.asList(keys));
            }
        }
    }

    private record PublishedAlert(String eventType, Long alertId, Long stationId, String stationName, String message) {}

    private static final class RecordingAlertEventBus extends AlertEventBus {
        final List<PublishedAlert> publishedEvents = new ArrayList<>();

        RecordingAlertEventBus(CacheAndLockService cacheAndLockService) {
            super(cacheAndLockService, null);
        }

        @Override
        public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
            publishedEvents.add(new PublishedAlert(eventType, alertId, stationId, stationName, message));
        }
    }

    private static final class RecordingTrafficIngestService extends TrafficIngestService {
        int invalidations = 0;

        RecordingTrafficIngestService(TrafficRecordMapper recordMapper,
                                      RoadStationMapper stationMapper,
                                      CacheAndLockService cacheAndLockService) {
            super(recordMapper, stationMapper, cacheAndLockService, Runnable::run, 16, 10, 500L, false);
        }

        @Override
        public void invalidateStationCache() {
            invalidations++;
        }
    }
}
