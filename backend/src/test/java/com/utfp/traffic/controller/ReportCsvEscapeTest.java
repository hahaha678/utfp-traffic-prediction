package com.utfp.traffic.controller;

import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.service.ReportService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReportCsvEscapeTest {

    @Test
    void mismatchedStationAndDistrictReturnsHeaderOnlyWithoutBlankRows() throws Exception {
        RoadStationMapper stationMapper = mock(RoadStationMapper.class);
        TrafficRecordMapper recordMapper = mock(TrafficRecordMapper.class);
        CongestionAlertMapper alertMapper = mock(CongestionAlertMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);

        when(stationMapper.selectList(any())).thenReturn(Collections.emptyList());
        ReportService reportService = new ReportService(stationMapper, recordMapper, alertMapper, userMapper);
        ReportController controller = new ReportController(reportService);

        ResponseEntity<StreamingResponseBody> resp = controller.exportTrafficReport(1L, "市中区", 10, null, null);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("attachment; filename=\"traffic_report.csv\"",
                resp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
        assertNotNull(resp.getBody());

        String raw = drainStream(resp.getBody());
        assertTrue(raw.startsWith("\uFEFF"), "CSV 导出必须带 UTF-8 BOM");
        String csv = raw.replace("\uFEFF", "").trim();
        assertEquals("卡口编号,卡口名称,行政区,采集时间,车流量(辆/h),平均车速(km/h),车道占有率(%),拥堵等级", csv);
        verifyNoInteractions(recordMapper);
    }

    @Test
    void streamingExportNeutralizesFormulaInjectionAndEscapesRfc4180() throws Exception {
        RoadStationMapper stationMapper = mock(RoadStationMapper.class);
        TrafficRecordMapper recordMapper = mock(TrafficRecordMapper.class);
        CongestionAlertMapper alertMapper = mock(CongestionAlertMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);

        RoadStation st = new RoadStation();
        st.setId(1L);
        st.setStationCode("=JN-001");
        st.setStationName("历下区,经十路\"主干道\"");
        st.setDistrict("+历下区");

        TrafficRecord rec = new TrafficRecord();
        rec.setStationId(1L);
        rec.setRecordTime(LocalDateTime.of(2026, 3, 15, 8, 30, 0));
        rec.setFlowCount(1300);
        rec.setAvgSpeed(new BigDecimal("22.5"));
        rec.setOccupancy(new BigDecimal("61.2"));
        rec.setCongestionLevel(2);

        Page<TrafficRecord> page = new Page<>(1, 500, false);
        page.setRecords(List.of(rec));

        when(recordMapper.selectPage(any(), any())).thenReturn(page);
        when(stationMapper.selectBatchIds(any())).thenReturn(List.of(st));

        ReportController controller = new ReportController(
                new ReportService(stationMapper, recordMapper, alertMapper, userMapper));

        ResponseEntity<StreamingResponseBody> resp = controller.exportTrafficReport(null, null, 500, null, null);
        assertEquals(200, resp.getStatusCode().value());
        String raw = drainStream(resp.getBody());
        assertTrue(raw.startsWith("\uFEFF"));
        String[] lines = raw.substring(1).trim().split("\n");
        assertEquals(2, lines.length);
        assertEquals("'=JN-001,\"历下区,经十路\"\"主干道\"\"\",'+历下区,2026-03-15 08:30:00,1300,22.5,61.2,拥堵", lines[1]);
    }

    @Test
    void nullAndEmptyReturnEmptyString() {
        assertEquals("", ReportController.escapeCsvCell(null));
        assertEquals("", ReportController.escapeCsvCell(""));
    }

    @Test
    void normalValuesAreReturnedAsIs() {
        assertEquals("JN-001", ReportController.escapeCsvCell("JN-001"));
        assertEquals("经十路与千佛山路交叉口", ReportController.escapeCsvCell("经十路与千佛山路交叉口"));
        assertEquals("1280", ReportController.escapeCsvCell(1280));
        assertEquals("28.5", ReportController.escapeCsvCell(new BigDecimal("28.5")));
    }

    @Test
    void rfc4180SpecialCharactersAreQuotedAndEscaped() {
        assertEquals("\"历下区,经十路\"", ReportController.escapeCsvCell("历下区,经十路"));
        assertEquals("\"\"\"严重\"\"拥堵\"", ReportController.escapeCsvCell("\"严重\"拥堵"));
        assertEquals("\"第一行\n第二行\"", ReportController.escapeCsvCell("第一行\n第二行"));
        assertEquals("\"含逗号,与\"\"引号\"\"和\n换行\"", ReportController.escapeCsvCell("含逗号,与\"引号\"和\n换行"));
    }

    @Test
    void formulaInjectionPrefixesAreNeutralizedWithLeadingApostrophe() {
        assertEquals("'=SUM(A1:A10)", ReportController.escapeCsvCell("=SUM(A1:A10)"));
        assertEquals("'+1+2", ReportController.escapeCsvCell("+1+2"));
        assertEquals("'-100", ReportController.escapeCsvCell("-100"));
        assertEquals("'@cmd|' /C calc'!A0", ReportController.escapeCsvCell("@cmd|' /C calc'!A0"));
        assertEquals("'\tTAB", ReportController.escapeCsvCell("\tTAB"));
        assertEquals("\"'=HYPERLINK(\"\"http://evil\"\",\"\"click\"\")\"",
                ReportController.escapeCsvCell("=HYPERLINK(\"http://evil\",\"click\")"));
        assertEquals("\"'\rCR\"", ReportController.escapeCsvCell("\rCR"));
    }

    private static String drainStream(StreamingResponseBody body) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        body.writeTo(baos);
        return baos.toString(StandardCharsets.UTF_8);
    }
}
