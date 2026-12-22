package com.utfp.traffic.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.controller.AlertController;
import com.utfp.traffic.controller.DashboardController;
import com.utfp.traffic.dto.alert.DispatchAlertRequest;
import com.utfp.traffic.dto.alert.HandleAlertRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.AuditLogAspect;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.alert.AlertVO;
import com.utfp.traffic.vo.alert.DispatchAlertVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AlertServiceTest {

    @Mock
    private CongestionAlertMapper alertMapper;
    @Mock
    private RoadStationMapper stationMapper;
    @Mock
    private TrafficRecordMapper recordMapper;
    @Mock
    private SysUserMapper userMapper;

    private List<String> timeline;
    private TransactionTemplate recordingTx;
    private CacheAndLockService recordingCache;
    private AlertEventBus recordingBus;
    private DeepSeekClient dummyDeepSeek;
    private AlertService alertService;

    @BeforeEach
    void setUp() {
        timeline = new ArrayList<>();
        recordingTx = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                timeline.add("TX_BEGIN");
                T result = action.doInTransaction(new SimpleTransactionStatus());
                timeline.add("TX_COMMIT");
                return result;
            }
        };
        recordingCache = new CacheAndLockService(null, false) {
            @Override
            public void evictCache(String... keys) {
                timeline.add("EVICT_CACHE");
                super.evictCache(keys);
            }

            @Override
            public void unlock(String lockKey, String ownerToken) {
                timeline.add("UNLOCK");
                super.unlock(lockKey, ownerToken);
            }
        };
        recordingBus = new AlertEventBus(recordingCache, null) {
            @Override
            public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
                timeline.add("PUBLISH:" + eventType);
            }
        };
        dummyDeepSeek = new DeepSeekClient("", "https://api.deepseek.com", "deepseek-chat", null);
        alertService = new AlertService(
                alertMapper, stationMapper, recordMapper, userMapper,
                dummyDeepSeek, recordingCache, recordingBus, null, recordingTx);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @SuppressWarnings("unchecked")
    void listPagedUsesMyBatisPlusPageAndEnrichesBatchRelations() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(5L);
        alert.setStationId(10L);
        alert.setHandlerId(2L);
        alert.setStatus(1);
        alert.setVersion(null);

        RoadStation st = new RoadStation();
        st.setId(10L);
        st.setStationName("经十路东口");
        st.setDistrict("历下区");

        SysUser handler = new SysUser();
        handler.setId(2L);
        handler.setUsername("disp1");
        handler.setRealName("张调度");

        when(alertMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            Page<CongestionAlert> p = inv.getArgument(0);
            p.setTotal(42L);
            p.setRecords(List.of(alert));
            return p;
        });
        when(stationMapper.selectByIds(anyCollection())).thenReturn(List.of(st));
        when(userMapper.selectByIds(anyCollection())).thenReturn(List.of(handler));

        PageResult<AlertVO> res = alertService.listPaged(1, 10L, 0, 500);
        assertEquals(42L, res.total());
        assertEquals(1, res.page());
        assertEquals(100, res.size());
        assertEquals(1, res.records().size());
        AlertVO vo = res.records().get(0);
        assertEquals("经十路东口", vo.stationName());
        assertEquals("张调度", vo.handlerName());
        assertEquals(0, vo.version());
        verify(alertMapper, never()).selectCount(any());
        verify(alertMapper, never()).selectList(any());
    }

    @Test
    void handleAlertCommitsTransactionBeforeCacheEvictionAndEventPublish() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(100L);
        alert.setStationId(10L);
        alert.setStatus(0);
        alert.setVersion(1);

        RoadStation st = new RoadStation();
        st.setId(10L);
        st.setStationName("泉城路卡口");

        when(alertMapper.selectById(100L)).thenReturn(alert);
        when(alertMapper.handleAlertOptimistic(eq(100L), eq(7L), eq("疏导完成"), any(LocalDateTime.class), eq(1)))
                .thenAnswer(inv -> {
                    timeline.add("DB_UPDATE");
                    return 1;
                });
        when(stationMapper.selectById(10L)).thenReturn(st);

        CongestionAlert handled = alertService.handleAlert(100L, new HandleAlertRequest("疏导完成", 1), 7L);
        assertNotNull(handled);
        assertEquals(2, handled.getVersion());
        assertEquals(List.of("TX_BEGIN", "DB_UPDATE", "TX_COMMIT", "EVICT_CACHE", "PUBLISH:ALERT_HANDLED"), timeline);
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatchCommitsTransactionBeforeSideEffectsAndUsesNoCountTopOnePage() {
        RoadStation st = new RoadStation();
        st.setId(10L);
        st.setStationName("经十路卡口");
        st.setFlowThreshold(1000);

        when(stationMapper.selectById(10L)).thenReturn(st);
        ArgumentCaptor<Page<CongestionAlert>> pageCaptor = ArgumentCaptor.forClass(Page.class);
        when(alertMapper.selectPage(pageCaptor.capture(), any())).thenAnswer(inv -> {
            timeline.add("DB_DUP_CHECK");
            return Page.of(1, 1, false);
        });
        doAnswer(inv -> {
            timeline.add("DB_INSERT");
            CongestionAlert inserted = inv.getArgument(0);
            inserted.setId(88L);
            return 1;
        }).when(alertMapper).insert(any(CongestionAlert.class));

        List<String> audits = new ArrayList<>();
        AsyncAuditLogService auditService = new AsyncAuditLogService(null) {
            @Override
            public void recordAsync(Long userId, String action, String target, String clientIp) {
                audits.add(userId + "|" + action + "|" + target + "|" + clientIp);
            }
        };
        AspectJProxyFactory pf = new AspectJProxyFactory(new AlertController(alertService));
        pf.setProxyTargetClass(true);
        pf.addAspect(new AuditLogAspect(auditService));
        AlertController proxiedController = pf.getProxy();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new JwtAuthFilter.LoginUser(3L, "disp", "DISPATCHER"), null, List.of()));
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/alerts/dispatch");
        req.setRemoteAddr("10.0.0.9");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        ApiResponse<DispatchAlertVO> resp = proxiedController.dispatch(
                new DispatchAlertRequest(10L, 50L, 1500, "18:00", "LSTM", null, false));

        assertEquals(200, resp.getCode());
        assertTrue(resp.getData().created());
        assertFalse(resp.getData().duplicateDetected());
        assertEquals(88L, resp.getData().alert().getId());
        assertEquals(1L, pageCaptor.getValue().getCurrent());
        assertEquals(1L, pageCaptor.getValue().getSize());
        assertFalse(pageCaptor.getValue().searchCount(), "Top-1 dup check must disable COUNT query");
        assertEquals(
                List.of("TX_BEGIN", "DB_DUP_CHECK", "DB_INSERT", "TX_COMMIT", "EVICT_CACHE", "PUBLISH:ALERT_CREATED", "UNLOCK"),
                timeline);
        assertEquals(List.of("3|DISPATCH_ALERT|主动派发前瞻预警 #88（卡口 #10）|10.0.0.9"), audits);
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatchDuplicateSkipsAuditAndSideEffects() {
        RoadStation st = new RoadStation();
        st.setId(10L);
        st.setStationName("经十路卡口");
        st.setFlowThreshold(1000);

        CongestionAlert existing = new CongestionAlert();
        existing.setId(77L);
        existing.setStationId(10L);
        Page<CongestionAlert> existingPage = Page.of(1, 1, false);
        existingPage.setRecords(List.of(existing));

        when(stationMapper.selectById(10L)).thenReturn(st);
        when(alertMapper.selectPage(any(Page.class), any())).thenReturn(existingPage);

        List<String> audits = new ArrayList<>();
        AsyncAuditLogService auditService = new AsyncAuditLogService(null) {
            @Override
            public void recordAsync(Long userId, String action, String target, String clientIp) {
                audits.add(action);
            }
        };
        AspectJProxyFactory pf = new AspectJProxyFactory(new AlertController(alertService));
        pf.setProxyTargetClass(true);
        pf.addAspect(new AuditLogAspect(auditService));
        AlertController proxiedController = pf.getProxy();

        ApiResponse<DispatchAlertVO> resp = proxiedController.dispatch(
                new DispatchAlertRequest(10L, null, 1300, null, null, null, false));

        assertEquals(200, resp.getCode());
        assertFalse(resp.getData().created());
        assertTrue(resp.getData().duplicateDetected());
        assertEquals(77L, resp.getData().existingAlert().getId());
        assertTrue(audits.isEmpty(), "Duplicate branch must not emit audit log");
        assertFalse(timeline.contains("EVICT_CACHE"));
        assertFalse(timeline.contains("PUBLISH:ALERT_CREATED"));
        verify(alertMapper, never()).insert(any(CongestionAlert.class));
    }

    @Test
    void dispatchReturns429WhenLockContended() {
        RoadStation st = new RoadStation();
        st.setId(10L);
        when(stationMapper.selectById(10L)).thenReturn(st);

        CacheAndLockService busyLock = new CacheAndLockService(null, false) {
            @Override
            public boolean tryLock(String lockKey, String ownerToken, Duration ttl) {
                return false;
            }
        };
        AlertService contendedService = new AlertService(
                alertMapper, stationMapper, recordMapper, userMapper,
                dummyDeepSeek, busyLock, recordingBus, null, recordingTx);

        AlertService.DispatchResult res = contendedService.dispatch(
                new DispatchAlertRequest(10L, null, 1500, null, null, null, false));
        assertFalse(res.isSuccess());
        assertEquals(429, res.errorCode());
        assertEquals(DashboardController.CACHE_KEY_SUMMARY, "utfp:dashboard:summary");
    }
}
