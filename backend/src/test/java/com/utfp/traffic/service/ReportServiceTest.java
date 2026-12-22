package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.controller.ReportController;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReportServiceTest {

    private RoadStationMapper stationMapper;
    private TrafficRecordMapper recordMapper;
    private CongestionAlertMapper alertMapper;
    private SysUserMapper userMapper;
    private ReportService reportService;

    @BeforeEach
    void setUp() {
        stationMapper = mock(RoadStationMapper.class);
        recordMapper = mock(TrafficRecordMapper.class);
        alertMapper = mock(CongestionAlertMapper.class);
        userMapper = mock(SysUserMapper.class);
        reportService = new ReportService(stationMapper, recordMapper, alertMapper, userMapper);
    }

    @Test
    void exportAlertsReportUsesBoundedPageAndBatchLookupsWithoutFullTableScan() throws Exception {
        CongestionAlert a1 = new CongestionAlert();
        a1.setId(101L);
        a1.setStationId(10L);
        a1.setAlertType("REALTIME");
        a1.setSeverity(2);
        a1.setMessage("=CMD|' /C calc'!A0,严重拥堵");
        a1.setStatus(1);
        a1.setHandlerId(7L);
        a1.setHandleNote("-已调度信号灯");
        a1.setCreatedAt(LocalDateTime.of(2026, 3, 15, 8, 0, 0));
        a1.setHandledAt(LocalDateTime.of(2026, 3, 15, 8, 12, 0));

        CongestionAlert a2 = new CongestionAlert();
        a2.setId(102L);
        a2.setStationId(20L);
        a2.setAlertType("PREDICTED");
        a2.setSeverity(1);
        a2.setMessage("@预测30分钟后缓行");
        a2.setStatus(0);
        a2.setHandlerId(null);
        a2.setCreatedAt(LocalDateTime.of(2026, 3, 15, 9, 0, 0));

        Page<CongestionAlert> alertPage = Page.of(1, ReportService.DEFAULT_ALERT_EXPORT_MAX_ROWS, false);
        alertPage.setRecords(List.of(a1, a2));
        when(alertMapper.selectPage(any(), any())).thenReturn(alertPage);

        RoadStation s10 = new RoadStation();
        s10.setId(10L);
        s10.setStationName("经十路,东段");
        s10.setDistrict("历下区");

        RoadStation s20 = new RoadStation();
        s20.setId(20L);
        s20.setStationName("泉城路");
        s20.setDistrict("历下区");
        when(stationMapper.selectBatchIds(anyCollection())).thenReturn(List.of(s10, s20));

        SysUser u7 = new SysUser();
        u7.setId(7L);
        u7.setUsername("ops01");
        u7.setRealName("张工");
        when(userMapper.selectBatchIds(anyCollection())).thenReturn(List.of(u7));

        ReportController controller = new ReportController(reportService);
        ResponseEntity<StreamingResponseBody> resp = controller.exportAlertsReport(null, null, null, null);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("attachment; filename=\"alerts_report.csv\"",
                resp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));

        String raw = drainStream(resp.getBody());
        assertTrue(raw.startsWith("\uFEFF"));
        String[] lines = raw.substring(1).trim().split("\n");
        assertEquals(3, lines.length);
        assertEquals("工单ID,卡口名称,行政区,预警类型,严重程度,预警详情,状态,处置人,处置说明,创建时间,处置时间", lines[0]);
        assertEquals("101,\"经十路,东段\",历下区,实时拥堵,严重,\"'=CMD|' /C calc'!A0,严重拥堵\",已处理,张工,'-已调度信号灯,2026-03-15 08:00:00,2026-03-15 08:12:00",
                lines[1]);
        assertEquals("102,泉城路,历下区,预测前瞻,一般,'@预测30分钟后缓行,待处理,,,2026-03-15 09:00:00,",
                lines[2]);

        // 验证使用 Page.of(1, 5000, false) 防 OOM
        @SuppressWarnings("unchecked")
        ArgumentCaptor<IPage<CongestionAlert>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(alertMapper).selectPage(pageCaptor.capture(), any());
        assertEquals(1L, pageCaptor.getValue().getCurrent());
        assertEquals(5000L, pageCaptor.getValue().getSize());
        assertFalse(pageCaptor.getValue().searchCount());

        // 严禁全表拉取所有站点和用户
        verify(stationMapper, never()).selectList(any());
        verify(userMapper, never()).selectList(any());

        // 仅按需批量查询涉及的 stationIds / userIds
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Long>> stationIdsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(stationMapper).selectBatchIds(stationIdsCaptor.capture());
        assertEquals(Set.of(10L, 20L), Set.copyOf(stationIdsCaptor.getValue()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Long>> userIdsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(userMapper).selectBatchIds(userIdsCaptor.capture());
        assertEquals(Set.of(7L), Set.copyOf(userIdsCaptor.getValue()));
    }

    @Test
    void exportAlertsReportSkipsBatchQueriesWhenAlertsEmpty() throws Exception {
        Page<CongestionAlert> emptyPage = Page.of(1, 5000, false);
        emptyPage.setRecords(Collections.emptyList());
        when(alertMapper.selectPage(any(), any())).thenReturn(emptyPage);

        StreamingResponseBody body = reportService.exportAlertsReportStream(0, 1L);
        String raw = drainStream(body);
        assertTrue(raw.startsWith("\uFEFF"));
        assertEquals("工单ID,卡口名称,行政区,预警类型,严重程度,预警详情,状态,处置人,处置说明,创建时间,处置时间",
                raw.substring(1).trim());

        verify(stationMapper, never()).selectList(any());
        verify(stationMapper, never()).selectBatchIds(anyCollection());
        verify(userMapper, never()).selectList(any());
        verify(userMapper, never()).selectBatchIds(anyCollection());
    }

    @Test
    void exportTrafficReportWithoutFilterUsesPageAndBatchStationLookup() throws Exception {
        TrafficRecord rec = new TrafficRecord();
        rec.setStationId(3L);
        rec.setRecordTime(LocalDateTime.of(2026, 3, 15, 10, 0, 0));
        rec.setFlowCount(920);
        rec.setAvgSpeed(new BigDecimal("31.0"));
        rec.setOccupancy(new BigDecimal("35.0"));
        rec.setCongestionLevel(1);

        Page<TrafficRecord> recPage = Page.of(1, 5000, false);
        recPage.setRecords(List.of(rec));
        when(recordMapper.selectPage(any(), any())).thenReturn(recPage);

        RoadStation st = new RoadStation();
        st.setId(3L);
        st.setStationCode("JN-003");
        st.setStationName("和平路");
        st.setDistrict("历下区");
        when(stationMapper.selectBatchIds(anyCollection())).thenReturn(List.of(st));

        StreamingResponseBody body = reportService.exportTrafficReportStream(null, null, 99999);
        String raw = drainStream(body);
        assertTrue(raw.contains("JN-003,和平路,历下区,2026-03-15 10:00:00,920,31.0,35.0,缓行"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<IPage<TrafficRecord>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(recordMapper).selectPage(pageCaptor.capture(), any());
        assertEquals(5000L, pageCaptor.getValue().getSize());
        assertFalse(pageCaptor.getValue().searchCount());
        verify(stationMapper, never()).selectList(any());
        verify(stationMapper).selectBatchIds(anyCollection());
    }

    @Test
    void reportControllerHasSingleCleanConstructor() {
        assertEquals(1, ReportController.class.getConstructors().length);
    }

    private static String drainStream(StreamingResponseBody body) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        body.writeTo(baos);
        return baos.toString(StandardCharsets.UTF_8);
    }
}
