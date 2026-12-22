package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.dto.user.CreateUserRequest;
import com.utfp.traffic.dto.user.ResetPasswordRequest;
import com.utfp.traffic.dto.user.UpdateUserRequest;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.AuditLogAspect;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.UserAuthCacheService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.PredictionTaskMapper;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AsyncAuditLogService;
import com.utfp.traffic.service.UserService;
import com.utfp.traffic.vo.PageResult;
import com.utfp.traffic.vo.user.UserVO;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserControllerTest {

    @Mock
    private SysUserMapper userMapper;
    @Mock
    private SysAuditLogMapper auditLogMapper;
    @Mock
    private PredictionTaskMapper predictionTaskMapper;
    @Mock
    private CongestionAlertMapper congestionAlertMapper;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private HttpServletRequest httpReq;

    private UserController controller;
    private Authentication adminAuth;

    @BeforeEach
    void setUp() {
        AsyncAuditLogService asyncAuditLogService = new AsyncAuditLogService(auditLogMapper);
        UserService userService = new UserService(
                userMapper, predictionTaskMapper, congestionAlertMapper,
                passwordEncoder, null, null);
        controller = wrapWithAuditAspect(new UserController(userService), asyncAuditLogService);

        JwtAuthFilter.LoginUser principal = new JwtAuthFilter.LoginUser(1L, "admin", "ADMIN");
        adminAuth = new UsernamePasswordAuthenticationToken(principal, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(adminAuth);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(httpReq));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    private UserController wrapWithAuditAspect(UserController target, AsyncAuditLogService auditService) {
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAspect(new AuditLogAspect(auditService));
        return proxyFactory.getProxy();
    }

    @Test
    @SuppressWarnings("unchecked")
    void listReturnsMaskedUserVOsAndClampsPagination() {
        SysUser u = new SysUser();
        u.setId(1L);
        u.setUsername("admin");
        u.setPasswordHash("$2a$10$secretHashMustNotLeak");
        u.setRealName("系统管理员");
        u.setRole("ADMIN");
        u.setStatus(1);
        u.setCreatedAt(LocalDateTime.of(2026, 1, 1, 8, 0));

        when(userMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            Page<SysUser> reqPage = inv.getArgument(0);
            reqPage.setTotal(1L);
            reqPage.setRecords(List.of(u));
            return reqPage;
        });

        ApiResponse<PageResult<UserVO>> resp = controller.list(null, null, null, 0, 500);
        assertEquals(200, resp.getCode());
        PageResult<UserVO> data = resp.getData();
        assertNotNull(data);
        assertEquals(1L, data.total());
        assertEquals(1, data.page());
        assertEquals(100, data.size());
        List<UserVO> records = data.records();
        assertEquals(1, records.size());
        assertEquals("admin", records.get(0).username());
        assertEquals("系统管理员", records.get(0).realName());
        verify(userMapper, never()).selectCount(any());
        verify(userMapper, never()).selectList(any());
    }

    @Test
    void createValidatesInputsAndEncodesPassword() {
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("secret123")).thenReturn("$2a$encoded");
        when(httpReq.getRemoteAddr()).thenReturn("127.0.0.1");
        doAnswer(inv -> {
            SysUser inserted = inv.getArgument(0);
            inserted.setId(99L);
            return 1;
        }).when(userMapper).insert(any(SysUser.class));

        ApiResponse<UserVO> resp = controller.create(
                new CreateUserRequest("  op1  ", "secret123", "调度员1", "dispatcher", null));
        assertEquals(200, resp.getCode());
        assertEquals("op1", resp.getData().username());
        assertEquals("DISPATCHER", resp.getData().role());
        assertEquals(1, resp.getData().status());
        ArgumentCaptor<SysAuditLog> auditCaptor = ArgumentCaptor.forClass(SysAuditLog.class);
        verify(auditLogMapper, times(1)).insert(auditCaptor.capture());
        assertEquals(1L, auditCaptor.getValue().getUserId());
        assertEquals("CREATE_USER", auditCaptor.getValue().getAction());
        assertEquals("新增用户 #99 op1（角色=DISPATCHER，状态=启用）", auditCaptor.getValue().getTarget());
        assertEquals("127.0.0.1", auditCaptor.getValue().getClientIp());

        assertThrows(IllegalArgumentException.class, () -> controller.create(
                new CreateUserRequest("op2", "123", "短密码", "DISPATCHER", 1)));
        verify(auditLogMapper, times(1)).insert(any(SysAuditLog.class));
    }

    @Test
    void updateBlocksSelfDisableAndSelfDemotionAndLastAdminDisable() {
        SysUser self = new SysUser();
        self.setId(1L);
        self.setUsername("admin");
        self.setRealName("管理员");
        self.setRole("ADMIN");
        self.setStatus(1);
        when(userMapper.selectById(1L)).thenReturn(self);

        IllegalArgumentException disableSelf = assertThrows(IllegalArgumentException.class, () ->
                controller.update(1L, new UpdateUserRequest(null, null, 0), adminAuth));
        assertTrue(disableSelf.getMessage().contains("停用当前登录"));

        IllegalArgumentException demoteSelf = assertThrows(IllegalArgumentException.class, () ->
                controller.update(1L, new UpdateUserRequest(null, "DISPATCHER", null), adminAuth));
        assertTrue(demoteSelf.getMessage().contains("降级"));

        SysUser otherAdmin = new SysUser();
        otherAdmin.setId(2L);
        otherAdmin.setUsername("admin2");
        otherAdmin.setRealName("副管理员");
        otherAdmin.setRole("ADMIN");
        otherAdmin.setStatus(1);
        when(userMapper.selectById(2L)).thenReturn(otherAdmin);
        when(userMapper.selectCount(any())).thenReturn(0L);

        IllegalArgumentException lastAdmin = assertThrows(IllegalArgumentException.class, () ->
                controller.update(2L, new UpdateUserRequest(null, null, 0), adminAuth));
        assertTrue(lastAdmin.getMessage().contains("最后一个管理员"));
    }

    @Test
    void deleteBlocksSelfBuiltinAdminAndRelatedRecords() {
        SysUser self = new SysUser();
        self.setId(1L);
        self.setUsername("admin");
        self.setRole("ADMIN");
        self.setStatus(1);
        when(userMapper.selectById(1L)).thenReturn(self);

        assertThrows(IllegalArgumentException.class, () -> controller.delete(1L, adminAuth));

        SysUser builtinAdmin = new SysUser();
        builtinAdmin.setId(10L);
        builtinAdmin.setUsername("Admin");
        builtinAdmin.setRole("ADMIN");
        builtinAdmin.setStatus(1);
        when(userMapper.selectById(10L)).thenReturn(builtinAdmin);

        IllegalArgumentException builtinEx = assertThrows(IllegalArgumentException.class,
                () -> controller.delete(10L, adminAuth));
        assertTrue(builtinEx.getMessage().contains("内置 admin"));

        SysUser dispatcherWithAlert = new SysUser();
        dispatcherWithAlert.setId(20L);
        dispatcherWithAlert.setUsername("disp1");
        dispatcherWithAlert.setRole("DISPATCHER");
        dispatcherWithAlert.setStatus(1);
        when(userMapper.selectById(20L)).thenReturn(dispatcherWithAlert);
        when(predictionTaskMapper.selectCount(any())).thenReturn(0L);
        when(congestionAlertMapper.selectCount(any())).thenReturn(2L);

        IllegalArgumentException linkedEx = assertThrows(IllegalArgumentException.class,
                () -> controller.delete(20L, adminAuth));
        assertTrue(linkedEx.getMessage().contains("停用账号而非删除"));
    }

    @Test
    void resetPasswordValidatesMinLengthAndUpdatesHash() {
        SysUser user = new SysUser();
        user.setId(5L);
        user.setUsername("disp");
        when(userMapper.selectById(5L)).thenReturn(user);

        assertThrows(IllegalArgumentException.class, () ->
                controller.resetPassword(5L, new ResetPasswordRequest("12345")));

        when(passwordEncoder.encode("newPass123")).thenReturn("$2a$newHash");
        when(httpReq.getRemoteAddr()).thenReturn("127.0.0.1");

        ApiResponse<Void> resp = controller.resetPassword(5L, new ResetPasswordRequest("newPass123"));
        assertEquals(200, resp.getCode());
        assertEquals("$2a$newHash", user.getPasswordHash());
        verify(userMapper, times(1)).updateById(user);
        ArgumentCaptor<SysAuditLog> auditCaptor = ArgumentCaptor.forClass(SysAuditLog.class);
        verify(auditLogMapper, times(1)).insert(auditCaptor.capture());
        assertEquals(1L, auditCaptor.getValue().getUserId());
        assertEquals("RESET_USER_PASSWORD", auditCaptor.getValue().getAction());
        assertEquals("重置用户 #5 的登录密码", auditCaptor.getValue().getTarget());
        assertEquals("127.0.0.1", auditCaptor.getValue().getClientIp());
    }

    @Test
    void createUpdateAndDeleteEvictUserAuthCacheAndRecordAsyncAudit() {
        List<Long> evictedUserIds = new ArrayList<>();
        UserAuthCacheService recordingAuthCache = new UserAuthCacheService(
                new CacheAndLockService(null, false), userMapper) {
            @Override
            public void evict(Long userId) {
                evictedUserIds.add(userId);
                super.evict(userId);
            }
        };
        List<String> recordedAudits = new ArrayList<>();
        List<String> recordedTargets = new ArrayList<>();
        AsyncAuditLogService recordingAuditService = new AsyncAuditLogService(auditLogMapper) {
            @Override
            public void recordAsync(Long userId, String action, String target, String clientIp) {
                recordedAudits.add(userId + "|" + action + "|" + clientIp);
                recordedTargets.add(target);
            }
        };

        UserService cachedService = new UserService(
                userMapper, predictionTaskMapper, congestionAlertMapper,
                passwordEncoder, recordingAuthCache, null);
        UserController cachedController = wrapWithAuditAspect(new UserController(cachedService), recordingAuditService);

        when(httpReq.getRemoteAddr()).thenReturn("127.0.0.1");

        // 1. create -> evicts newly created userId (clears any NULL sentinel)
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("secret123")).thenReturn("$2a$encoded");
        doAnswer(inv -> {
            SysUser inserted = inv.getArgument(0);
            inserted.setId(88L);
            return 1;
        }).when(userMapper).insert(any(SysUser.class));

        ApiResponse<UserVO> createResp = cachedController.create(
                new CreateUserRequest("disp88", "secret123", "调度员88", "DISPATCHER", 1));
        assertEquals(200, createResp.getCode());
        assertEquals(List.of(88L), evictedUserIds);
        assertEquals(List.of("1|CREATE_USER|127.0.0.1"), recordedAudits);

        // 2. update -> evicts updated userId immediately
        SysUser existing = new SysUser();
        existing.setId(88L);
        existing.setUsername("disp88");
        existing.setRealName("调度员88");
        existing.setRole("DISPATCHER");
        existing.setStatus(1);
        when(userMapper.selectById(88L)).thenReturn(existing);

        ApiResponse<UserVO> updateResp = cachedController.update(
                88L, new UpdateUserRequest("调度员88改", null, 0), adminAuth);
        assertEquals(200, updateResp.getCode());
        assertEquals(List.of(88L, 88L), evictedUserIds);
        assertEquals(List.of("1|CREATE_USER|127.0.0.1", "1|UPDATE_USER|127.0.0.1"), recordedAudits);

        // 3. delete -> evicts deleted userId immediately & records declarative @AuditLog
        when(predictionTaskMapper.selectCount(any())).thenReturn(0L);
        when(congestionAlertMapper.selectCount(any())).thenReturn(0L);

        ApiResponse<Void> deleteResp = cachedController.delete(88L, adminAuth);
        assertEquals(200, deleteResp.getCode());
        assertEquals(List.of(88L, 88L, 88L), evictedUserIds);
        assertEquals(List.of("1|CREATE_USER|127.0.0.1", "1|UPDATE_USER|127.0.0.1", "1|DELETE_USER|127.0.0.1"), recordedAudits);
        assertEquals(List.of(
                "新增用户 #88 disp88（角色=DISPATCHER，状态=启用）",
                "更新用户 #88 disp88（角色=DISPATCHER，状态=停用）",
                "删除用户 #88"
        ), recordedTargets);
        verify(auditLogMapper, never()).insert(any(SysAuditLog.class));
    }
}
