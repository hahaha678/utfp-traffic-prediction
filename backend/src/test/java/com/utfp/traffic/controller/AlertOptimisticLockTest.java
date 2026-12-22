package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.client.DeepSeekClient;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.common.ConflictException;
import com.utfp.traffic.dto.alert.AiChatRequest;
import com.utfp.traffic.dto.alert.DispatchAlertRequest;
import com.utfp.traffic.dto.alert.HandleAlertRequest;
import com.utfp.traffic.dto.user.CreateUserRequest;
import com.utfp.traffic.dto.user.LoginRequest;
import com.utfp.traffic.entity.CongestionAlert;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.infra.AlertEventBus;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.AuditLogAspect;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.Idempotent;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AlertService;
import com.utfp.traffic.service.AsyncAuditLogService;
import com.utfp.traffic.vo.alert.AlertVO;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AlertOptimisticLockTest {

    @Mock
    private CongestionAlertMapper alertMapper;
    @Mock
    private RoadStationMapper stationMapper;
    @Mock
    private TrafficRecordMapper recordMapper;
    @Mock
    private SysAuditLogMapper auditLogMapper;
    @Mock
    private SysUserMapper userMapper;
    @Mock
    private HttpServletRequest httpReq;

    private StubDeepSeekClient deepSeekClient;
    private RecordingCacheAndLockService cacheAndLockService;
    private RecordingAlertEventBus alertEventBus;
    private ControlledSseExecutor aiSseExecutor;
    private RecordingAsyncAuditLogService asyncAuditLogService;

    private AlertController controller;
    private Authentication dispatcherAuth;

    @BeforeAll
    static void initMybatisPlusTableInfo() {
        if (TableInfoHelper.getTableInfo(CongestionAlert.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                    CongestionAlert.class);
        }
    }

    @BeforeEach
    void setUp() {
        deepSeekClient = new StubDeepSeekClient();
        cacheAndLockService = new RecordingCacheAndLockService();
        alertEventBus = new RecordingAlertEventBus(cacheAndLockService);
        aiSseExecutor = new ControlledSseExecutor();
        asyncAuditLogService = new RecordingAsyncAuditLogService(auditLogMapper);

        AlertService alertService = new AlertService(
                alertMapper, stationMapper, recordMapper, userMapper,
                deepSeekClient, cacheAndLockService, alertEventBus,
                aiSseExecutor, null);
        AlertController rawController = new AlertController(alertService);
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(rawController);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAspect(new AuditLogAspect(asyncAuditLogService));
        controller = proxyFactory.getProxy();

        JwtAuthFilter.LoginUser principal = new JwtAuthFilter.LoginUser(1L, "admin", "ADMIN");
        dispatcherAuth = new UsernamePasswordAuthenticationToken(principal, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(dispatcherAuth);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpReq));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @SuppressWarnings("unchecked")
    void enrichAlertsIncludesVersionAndDefaultsNullToZero() {
        RoadStation station = new RoadStation();
        station.setId(100L);
        station.setStationName("经十路与历山路交叉口");
        station.setDistrict("历下区");

        CongestionAlert withVersion = new CongestionAlert();
        withVersion.setId(1L);
        withVersion.setStationId(100L);
        withVersion.setStatus(0);
        withVersion.setVersion(3);

        CongestionAlert nullVersion = new CongestionAlert();
        nullVersion.setId(2L);
        nullVersion.setStationId(100L);
        nullVersion.setStatus(0);
        nullVersion.setVersion(null);

        when(alertMapper.selectList(any())).thenReturn(List.of(withVersion, nullVersion));
        when(stationMapper.selectByIds(anyCollection())).thenReturn(List.of(station));

        ApiResponse<?> resp = controller.list(null, null, null, null);
        assertEquals(200, resp.getCode());
        List<AlertVO> items = (List<AlertVO>) resp.getData();
        assertEquals(2, items.size());
        assertEquals(3, items.get(0).version());
        assertEquals(0, items.get(1).version());
        assertEquals("经十路与历山路交叉口", items.get(0).stationName());
        assertEquals("历下区", items.get(0).district());
    }

    @Test
    void handleOptimisticCasSucceedsWhenOneRowAffected() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(10L);
        alert.setStationId(100L);
        alert.setStatus(0);
        alert.setVersion(2);

        RoadStation station = new RoadStation();
        station.setId(100L);
        station.setStationName("经十路主干道");

        when(alertMapper.selectById(10L)).thenReturn(alert);
        when(alertMapper.handleAlertOptimistic(
                eq(10L), eq(1L), eq("已延长绿灯配时 15 秒"), any(LocalDateTime.class), eq(2)))
                .thenReturn(1);
        when(stationMapper.selectById(100L)).thenReturn(station);
        when(httpReq.getRemoteAddr()).thenReturn("127.0.0.1");

        ApiResponse<CongestionAlert> resp = controller.handle(
                10L, new HandleAlertRequest("已延长绿灯配时 15 秒", 2), dispatcherAuth);

        assertEquals(200, resp.getCode());
        assertNotNull(resp.getData());
        assertEquals(1, resp.getData().getStatus());
        assertEquals(1L, resp.getData().getHandlerId());
        assertEquals("已延长绿灯配时 15 秒", resp.getData().getHandleNote());
        assertEquals(3, resp.getData().getVersion());

        verify(alertMapper, never()).updateById(any(CongestionAlert.class));
        assertTrue(cacheAndLockService.evictedKeys.contains(DashboardController.CACHE_KEY_SUMMARY));
        assertEquals(1, alertEventBus.publishedEvents.size());
        assertTrue(alertEventBus.publishedEvents.get(0).contains("ALERT_HANDLED"));
        assertTrue(alertEventBus.publishedEvents.get(0).contains("经十路主干道"));
        assertEquals(1, asyncAuditLogService.recordedAudits.size());
        assertEquals("1|HANDLE_ALERT|完结预警工单 #10|127.0.0.1", asyncAuditLogService.recordedAudits.get(0));
        verify(auditLogMapper, never()).insert(any(SysAuditLog.class));
    }

    @Test
    void handleDefaultsVersionFromCurrentAlertWhenOmittedByLegacyCaller() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(11L);
        alert.setStationId(100L);
        alert.setStatus(0);
        alert.setVersion(4);

        when(alertMapper.selectById(11L)).thenReturn(alert);
        when(alertMapper.handleAlertOptimistic(
                eq(11L), eq(1L), eq("旧版调用处置"), any(LocalDateTime.class), eq(4)))
                .thenReturn(1);
        when(httpReq.getRemoteAddr()).thenReturn("10.0.0.1");

        ApiResponse<CongestionAlert> resp = controller.handle(
                11L, new HandleAlertRequest("旧版调用处置"), dispatcherAuth);

        assertEquals(200, resp.getCode());
        assertEquals(5, resp.getData().getVersion());
        verify(alertMapper, times(1)).handleAlertOptimistic(
                eq(11L), eq(1L), eq("旧版调用处置"), any(LocalDateTime.class), eq(4));
    }

    @Test
    void handleThrowsConflictExceptionWhenZeroRowsAffected() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(12L);
        alert.setStationId(100L);
        alert.setStatus(0);
        alert.setVersion(0);

        when(alertMapper.selectById(12L)).thenReturn(alert);
        when(alertMapper.handleAlertOptimistic(
                eq(12L), eq(1L), eq("并发抢单处置"), any(LocalDateTime.class), eq(0)))
                .thenReturn(0);

        ConflictException ex = assertThrows(ConflictException.class, () ->
                controller.handle(12L, new HandleAlertRequest("并发抢单处置", 0), dispatcherAuth));

        assertEquals("该预警工单已被他人处置或状态已变更，请刷新后重试", ex.getMessage());
        assertTrue(cacheAndLockService.evictedKeys.isEmpty());
        assertTrue(alertEventBus.publishedEvents.isEmpty());
        assertTrue(asyncAuditLogService.recordedAudits.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamAiAdviceUpdatesOnlyAiAdviceColumnViaLambdaUpdateWrapper() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(20L);
        alert.setStationId(200L);
        alert.setStatus(0);
        alert.setVersion(1);
        alert.setMessage("高峰流量超阈值");

        RoadStation station = new RoadStation();
        station.setId(200L);
        station.setStationName("泉城路卡口");
        station.setDistrict("历下区");
        station.setFlowThreshold(1200);

        when(alertMapper.selectById(20L)).thenReturn(alert);
        when(stationMapper.selectById(200L)).thenReturn(station);
        when(stationMapper.selectPage(any(Page.class), any())).thenReturn(Page.of(1, 6, false));
        when(recordMapper.selectPage(any(Page.class), any())).thenReturn(Page.of(1, 1, false));
        deepSeekClient.stubAdvice = "AI 疏导预案：东西向绿灯延长 15 秒";

        SseEmitter emitter = controller.streamAiAdvice(20L);
        assertNotNull(emitter);
        assertEquals(1, deepSeekClient.adviceCalls);

        verify(alertMapper, never()).updateById(any(CongestionAlert.class));
        ArgumentCaptor<LambdaUpdateWrapper<CongestionAlert>> wrapperCaptor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(alertMapper, times(1)).update(isNull(), wrapperCaptor.capture());

        LambdaUpdateWrapper<CongestionAlert> wrapper = wrapperCaptor.getValue();
        String sqlSet = wrapper.getSqlSet();
        assertNotNull(sqlSet);
        assertTrue(sqlSet.contains("ai_advice"), "Expected single-column update on ai_advice, got: " + sqlSet);
        assertFalse(sqlSet.contains("status"), "Single-column update must not touch status: " + sqlSet);
        assertFalse(sqlSet.contains("version"), "Single-column update must not touch version: " + sqlSet);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamAiAdviceCatchesRejectedExecutionAndSendsFallbackSseEvents() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(30L);
        alert.setStationId(300L);
        alert.setStatus(0);
        alert.setMessage("严重拥堵");

        when(alertMapper.selectById(30L)).thenReturn(alert);
        when(stationMapper.selectById(300L)).thenReturn(null);
        when(recordMapper.selectPage(any(Page.class), any())).thenReturn(Page.of(1, 1, false));
        aiSseExecutor.rejectionToThrow = new RejectedExecutionException("aiSseExecutor queue full");

        RecordingSseEmitter recordingEmitter = new RecordingSseEmitter();
        AlertService spyService = new AlertService(
                alertMapper, stationMapper, recordMapper, userMapper,
                deepSeekClient, cacheAndLockService, alertEventBus,
                aiSseExecutor, null) {
            @Override
            protected SseEmitter createSseEmitter() {
                return recordingEmitter;
            }
        };
        AlertController spyController = new AlertController(spyService);

        SseEmitter returned = assertDoesNotThrow(() -> spyController.streamAiAdvice(30L));
        assertSame(recordingEmitter, returned);
        assertTrue(recordingEmitter.completed, "Emitter should complete cleanly on rejection fallback");
        assertFalse(recordingEmitter.completedWithError, "Emitter must not fail with unhandled error");
        assertEquals(3, recordingEmitter.sentEvents.size(), "Should emit meta + chunk + done fallback events");
        assertTrue(recordingEmitter.sentEvents.get(0).contains("meta") && recordingEmitter.sentEvents.get(0).contains("fallback"));
        assertTrue(recordingEmitter.sentEvents.get(1).contains("chunk") && recordingEmitter.sentEvents.get(1).contains("降级"));
        assertTrue(recordingEmitter.sentEvents.get(2).contains("done") && recordingEmitter.sentEvents.get(2).contains("degraded"));
        assertEquals(0, deepSeekClient.adviceCalls);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamAiChatCatchesTaskRejectedExceptionAndSendsFallbackSseEvents() {
        CongestionAlert alert = new CongestionAlert();
        alert.setId(31L);
        alert.setStationId(301L);
        alert.setStatus(0);

        when(alertMapper.selectById(31L)).thenReturn(alert);
        when(stationMapper.selectById(301L)).thenReturn(null);
        when(recordMapper.selectPage(any(Page.class), any())).thenReturn(Page.of(1, 1, false));
        aiSseExecutor.rejectionToThrow = new TaskRejectedException("aiSseExecutor rejected");

        RecordingSseEmitter recordingEmitter = new RecordingSseEmitter();
        AlertService spyService = new AlertService(
                alertMapper, stationMapper, recordMapper, userMapper,
                deepSeekClient, cacheAndLockService, alertEventBus,
                aiSseExecutor, null) {
            @Override
            protected SseEmitter createSseEmitter() {
                return recordingEmitter;
            }
        };
        AlertController spyController = new AlertController(spyService);

        SseEmitter returned = assertDoesNotThrow(() ->
                spyController.streamAiChat(31L, new AiChatRequest("周边绕行方案？")));
        assertSame(recordingEmitter, returned);
        assertTrue(recordingEmitter.completed);
        assertFalse(recordingEmitter.completedWithError);
        assertEquals(3, recordingEmitter.sentEvents.size());
        assertTrue(recordingEmitter.sentEvents.get(0).contains("meta") && recordingEmitter.sentEvents.get(0).contains("fallback"));
        assertTrue(recordingEmitter.sentEvents.get(1).contains("chunk"));
        assertTrue(recordingEmitter.sentEvents.get(2).contains("done"));
    }

    @Test
    void rateLimitAndIdempotentAnnotationsConfiguredOnControllers() throws NoSuchMethodException {
        Method dispatchMethod = AlertController.class.getMethod("dispatch", DispatchAlertRequest.class);
        assertNotNull(dispatchMethod.getAnnotation(Idempotent.class));
        AuditLog dispatchAudit = dispatchMethod.getAnnotation(AuditLog.class);
        assertNotNull(dispatchAudit);
        assertEquals("DISPATCH_ALERT", dispatchAudit.action());

        Method handleMethod = AlertController.class.getMethod(
                "handle", Long.class, HandleAlertRequest.class, Authentication.class);
        assertNotNull(handleMethod.getAnnotation(Idempotent.class));
        AuditLog handleAudit = handleMethod.getAnnotation(AuditLog.class);
        assertNotNull(handleAudit);
        assertEquals("HANDLE_ALERT", handleAudit.action());

        Method createUserMethod = UserController.class.getMethod("create", CreateUserRequest.class);
        assertNotNull(createUserMethod.getAnnotation(Idempotent.class));
        AuditLog createUserAudit = createUserMethod.getAnnotation(AuditLog.class);
        assertNotNull(createUserAudit);
        assertEquals("CREATE_USER", createUserAudit.action());

        Method deleteUserMethod = UserController.class.getMethod("delete", Long.class, Authentication.class);
        AuditLog deleteUserAudit = deleteUserMethod.getAnnotation(AuditLog.class);
        assertNotNull(deleteUserAudit);
        assertEquals("DELETE_USER", deleteUserAudit.action());

        Method loginMethod = AuthController.class.getMethod("login", LoginRequest.class);
        RateLimit loginLimit = loginMethod.getAnnotation(RateLimit.class);
        assertNotNull(loginLimit);
        assertEquals(RateLimit.Dimension.IP, loginLimit.dimension());
        assertEquals(20, loginLimit.maxRequests());
        assertEquals(60, loginLimit.windowSeconds());
        assertEquals("auth:login", loginLimit.key());
        AuditLog loginAudit = loginMethod.getAnnotation(AuditLog.class);
        assertNotNull(loginAudit);
        assertEquals("LOGIN", loginAudit.action());

        Method runPredictMethod = PredictionController.class.getMethod(
                "run", PredictionController.RunPredictReq.class, Authentication.class);
        RateLimit runLimit = runPredictMethod.getAnnotation(RateLimit.class);
        assertNotNull(runLimit);
        assertEquals(RateLimit.Dimension.USER, runLimit.dimension());
        assertEquals(20, runLimit.maxRequests());
        assertEquals(60, runLimit.windowSeconds());

        Method comparePredictMethod = PredictionController.class.getMethod(
                "compare", PredictionController.ComparePredictReq.class, Authentication.class);
        RateLimit compareLimit = comparePredictMethod.getAnnotation(RateLimit.class);
        assertNotNull(compareLimit);
        assertEquals(RateLimit.Dimension.USER, compareLimit.dimension());
        assertEquals(20, compareLimit.maxRequests());
        assertEquals(60, compareLimit.windowSeconds());

        Method trafficExportMethod = ReportController.class.getMethod(
                "exportTrafficReport", Long.class, String.class, Integer.class, Authentication.class, HttpServletRequest.class);
        RateLimit trafficLimit = trafficExportMethod.getAnnotation(RateLimit.class);
        assertNotNull(trafficLimit);
        assertEquals(RateLimit.Dimension.USER, trafficLimit.dimension());
        assertEquals(15, trafficLimit.maxRequests());
        assertEquals(60, trafficLimit.windowSeconds());

        Method alertsExportMethod = ReportController.class.getMethod(
                "exportAlertsReport", Integer.class, Long.class, Authentication.class, HttpServletRequest.class);
        RateLimit alertsLimit = alertsExportMethod.getAnnotation(RateLimit.class);
        assertNotNull(alertsLimit);
        assertEquals(RateLimit.Dimension.USER, alertsLimit.dimension());
        assertEquals(15, alertsLimit.maxRequests());
        assertEquals(60, alertsLimit.windowSeconds());

        assertEquals(1, AlertController.class.getConstructors().length);
        assertEquals(1, UserController.class.getConstructors().length);
        assertEquals(1, AuthController.class.getConstructors().length);
    }

    private static class StubDeepSeekClient extends DeepSeekClient {
        String stubAdvice = "";
        int adviceCalls = 0;

        StubDeepSeekClient() {
            super("", "https://api.deepseek.com", "deepseek-chat", null);
        }

        @Override
        public String streamTrafficAdvice(Long alertId, Long stationId, String stationName, String district,
                                          int latestFlow, double latestSpeed, int threshold, String alertMsg,
                                          String nearbySummary, Consumer<String> onChunk, Consumer<String> onMode,
                                          BooleanSupplier isCancelled) {
            adviceCalls++;
            if (onMode != null) {
                onMode.accept("fallback");
            }
            if (onChunk != null && !stubAdvice.isEmpty()) {
                onChunk.accept(stubAdvice);
            }
            return stubAdvice;
        }
    }

    private static class RecordingCacheAndLockService extends CacheAndLockService {
        final List<String> evictedKeys = new ArrayList<>();

        RecordingCacheAndLockService() {
            super(null, false);
        }

        @Override
        public void evictCache(String... keys) {
            if (keys != null) {
                evictedKeys.addAll(Arrays.asList(keys));
            }
            super.evictCache(keys);
        }
    }

    private static class RecordingAlertEventBus extends AlertEventBus {
        final List<String> publishedEvents = new ArrayList<>();

        RecordingAlertEventBus(CacheAndLockService cacheAndLockService) {
            super(cacheAndLockService, null);
        }

        @Override
        public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
            publishedEvents.add(eventType + "|" + alertId + "|" + stationId + "|" + stationName + "|" + message);
        }
    }

    private static class ControlledSseExecutor extends ThreadPoolTaskExecutor {
        RejectedExecutionException rejectionToThrow;

        @Override
        public void execute(Runnable task) {
            if (rejectionToThrow != null) {
                throw rejectionToThrow;
            }
            task.run();
        }
    }

    private static class RecordingAsyncAuditLogService extends AsyncAuditLogService {
        final List<String> recordedAudits = new ArrayList<>();

        RecordingAsyncAuditLogService(SysAuditLogMapper auditLogMapper) {
            super(auditLogMapper);
        }

        @Override
        public void recordAsync(Long userId, String action, String target, String clientIp) {
            recordedAudits.add(userId + "|" + action + "|" + target + "|" + clientIp);
        }
    }

    private static class RecordingSseEmitter extends SseEmitter {
        final List<String> sentEvents = new ArrayList<>();
        boolean completed = false;
        boolean completedWithError = false;

        RecordingSseEmitter() {
            super(60_000L);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            Set<ResponseBodyEmitter.DataWithMediaType> built = builder.build();
            StringBuilder sb = new StringBuilder();
            for (ResponseBodyEmitter.DataWithMediaType part : built) {
                sb.append(part.getData());
            }
            sentEvents.add(sb.toString());
        }

        @Override
        public synchronized void complete() {
            completed = true;
            super.complete();
        }

        @Override
        public synchronized void completeWithError(Throwable ex) {
            completedWithError = true;
            super.completeWithError(ex);
        }
    }
}
