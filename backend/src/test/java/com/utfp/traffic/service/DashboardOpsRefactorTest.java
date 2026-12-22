package com.utfp.traffic.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.ai.TrafficAiTools;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.controller.AuditLogController;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.entity.TrafficRecord;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.vo.system.AuditLogVO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DashboardOpsRefactorTest {

    @Mock
    private SysAuditLogMapper auditLogMapper;
    @Mock
    private SysUserMapper userMapper;
    @Mock
    private RoadStationMapper stationMapper;
    @Mock
    private TrafficRecordMapper recordMapper;
    @Mock
    private CongestionAlertMapper alertMapper;

    @Test
    @SuppressWarnings("unchecked")
    void auditLogControllerUsesNoCountPageAndStrongTypedVo() {
        SysAuditLog log1 = new SysAuditLog();
        log1.setId(10L);
        log1.setUserId(1L);
        log1.setAction("START_SIMULATOR");
        log1.setTarget("启动模拟采集引擎");
        log1.setClientIp("127.0.0.1");
        log1.setCreatedAt(LocalDateTime.of(2026, 12, 22, 9, 0, 0));

        SysAuditLog log2 = new SysAuditLog();
        log2.setId(11L);
        log2.setUserId(null);
        log2.setAction("SYSTEM_TASK");
        log2.setTarget("系统定时任务");
        log2.setClientIp("127.0.0.1");
        log2.setCreatedAt(LocalDateTime.of(2026, 12, 22, 8, 55, 0));

        Page<SysAuditLog> page = Page.of(1, 200, false);
        page.setRecords(List.of(log1, log2));
        when(auditLogMapper.selectPage(any(), any())).thenReturn(page);

        SysUser admin = new SysUser();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setRealName("系统管理员");
        when(userMapper.selectByIds(anyCollection())).thenReturn(List.of(admin));

        AuditLogController controller = new AuditLogController(auditLogMapper, userMapper);
        ApiResponse<List<AuditLogVO>> resp = controller.list(500);

        assertEquals(200, resp.getCode());
        assertEquals(2, resp.getData().size());

        AuditLogVO first = resp.getData().get(0);
        assertEquals(10L, first.id());
        assertEquals(1L, first.userId());
        assertEquals("admin", first.username());
        assertEquals("系统管理员", first.realName());
        assertEquals("START_SIMULATOR", first.action());

        AuditLogVO second = resp.getData().get(1);
        assertEquals(11L, second.id());
        assertNull(second.userId());
        assertNull(second.username());
        assertNull(second.realName());

        ArgumentCaptor<Page<SysAuditLog>> pageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(auditLogMapper).selectPage(pageCaptor.capture(), any());
        assertEquals(1L, pageCaptor.getValue().getCurrent());
        assertEquals(200L, pageCaptor.getValue().getSize());
        assertFalse(pageCaptor.getValue().searchCount());
        verify(userMapper, never()).selectList(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void trafficAiToolsUseNoCountPagesWithoutLastLimit() {
        RoadStation station = new RoadStation();
        station.setId(1L);
        station.setStationCode("JN-001");
        station.setStationName("经十路历山路口");
        station.setDistrict("历下区");
        station.setFlowThreshold(1200);

        TrafficRecord latest = new TrafficRecord();
        latest.setStationId(1L);
        latest.setRecordTime(LocalDateTime.of(2026, 12, 22, 9, 15, 0));
        latest.setFlowCount(1350);
        latest.setAvgSpeed(BigDecimal.valueOf(18.5));
        latest.setOccupancy(BigDecimal.valueOf(62.4));
        latest.setCongestionLevel(2);

        Page<TrafficRecord> recPage = Page.of(1, 1, false);
        recPage.setRecords(List.of(latest));
        when(stationMapper.selectById(1L)).thenReturn(station);
        when(stationMapper.selectList(any())).thenReturn(List.of(station));
        when(recordMapper.selectPage(any(), any())).thenReturn(recPage);

        CongestionAlert handled = new CongestionAlert();
        handled.setId(99L);
        handled.setStationId(1L);
        handled.setHandledAt(LocalDateTime.of(2026, 12, 21, 18, 30, 0));
        handled.setHandleNote("实施东西向绿波放行 15 分钟");
        Page<CongestionAlert> alertPage = Page.of(1, 3, false);
        alertPage.setRecords(List.of(handled));
        when(alertMapper.selectPage(any(), any())).thenReturn(alertPage);

        TrafficAiTools tools = new TrafficAiTools(stationMapper, recordMapper, alertMapper);

        String realtime = tools.queryStationRealtimeStatus(1L);
        assertTrue(realtime.contains("经十路历山路口"));
        assertTrue(realtime.contains("1350"));
        assertTrue(realtime.contains("拥堵"));

        String nearby = tools.queryDistrictNearbyTraffic("历下区");
        assertTrue(nearby.contains("经十路历山路口"));
        assertTrue(nearby.contains("1350"));

        String cases = tools.queryRecentHandledCases(1L);
        assertTrue(cases.contains("工单#99"));
        assertTrue(cases.contains("绿波放行"));

        ArgumentCaptor<Page<TrafficRecord>> recPageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(recordMapper, org.mockito.Mockito.times(2)).selectPage(recPageCaptor.capture(), any());
        for (Page<TrafficRecord> captured : recPageCaptor.getAllValues()) {
            assertEquals(1L, captured.getCurrent());
            assertEquals(1L, captured.getSize());
            assertFalse(captured.searchCount());
        }

        ArgumentCaptor<Page<CongestionAlert>> alertPageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(alertMapper).selectPage(alertPageCaptor.capture(), any());
        assertEquals(1L, alertPageCaptor.getValue().getCurrent());
        assertEquals(3L, alertPageCaptor.getValue().getSize());
        assertFalse(alertPageCaptor.getValue().searchCount());

        verify(recordMapper, never()).selectOne(any());
        verify(alertMapper, never()).selectList(any());
    }
}
