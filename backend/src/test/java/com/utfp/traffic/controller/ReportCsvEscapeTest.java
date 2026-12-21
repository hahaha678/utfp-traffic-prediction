package com.utfp.traffic.controller;

import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ReportCsvEscapeTest {

    @Test
    void mismatchedStationAndDistrictReturnsHeaderOnlyWithoutBlankRows() {
        RoadStationMapper stationMapper = mock(RoadStationMapper.class);
        TrafficRecordMapper recordMapper = mock(TrafficRecordMapper.class);
        CongestionAlertMapper alertMapper = mock(CongestionAlertMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        SysAuditLogMapper auditLogMapper = mock(SysAuditLogMapper.class);

        when(stationMapper.selectList(any())).thenReturn(Collections.emptyList());
        ReportController controller = new ReportController(
                stationMapper, recordMapper, alertMapper, userMapper, auditLogMapper);

        ResponseEntity<byte[]> resp = controller.exportTrafficReport(1L, "市中区", 10, null, null);
        assertEquals(200, resp.getStatusCode().value());
        String csv = new String(resp.getBody(), StandardCharsets.UTF_8).replace("\uFEFF", "").trim();
        assertEquals("卡口编号,卡口名称,行政区,采集时间,车流量(辆/h),平均车速(km/h),车道占有率(%),拥堵等级", csv);
        verifyNoInteractions(recordMapper);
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
}
