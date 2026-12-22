package com.utfp.traffic.service;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.controller.AuthController;
import com.utfp.traffic.dto.user.CreateUserRequest;
import com.utfp.traffic.dto.user.LoginRequest;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.AuditLogAspect;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.UserAuthCacheService;
import com.utfp.traffic.mapper.CongestionAlertMapper;
import com.utfp.traffic.mapper.PredictionTaskMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import com.utfp.traffic.vo.user.AuthUserVO;
import com.utfp.traffic.vo.user.HealthVO;
import com.utfp.traffic.vo.user.LoginVO;
import com.utfp.traffic.vo.user.LogoutVO;
import com.utfp.traffic.vo.user.UserVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private SysUserMapper userMapper;
    @Mock
    private PredictionTaskMapper predictionTaskMapper;
    @Mock
    private CongestionAlertMapper congestionAlertMapper;
    @Mock
    private PasswordEncoder passwordEncoder;

    private List<String> timeline;
    private TransactionTemplate recordingTx;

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
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void createUserCommitsTransactionBeforeEvictingAuthCache() {
        UserAuthCacheService recordingCache = new UserAuthCacheService(
                new CacheAndLockService(null, false), userMapper) {
            @Override
            public void evict(Long userId) {
                timeline.add("EVICT_USER:" + userId);
                super.evict(userId);
            }
        };
        UserService userService = new UserService(
                userMapper, predictionTaskMapper, congestionAlertMapper,
                passwordEncoder, recordingCache, recordingTx);

        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("pass1234")).thenReturn("$2a$encoded");
        doAnswer(inv -> {
            timeline.add("DB_INSERT");
            SysUser u = inv.getArgument(0);
            u.setId(42L);
            return 1;
        }).when(userMapper).insert(any(SysUser.class));

        UserVO created = userService.createUser(new CreateUserRequest("op42", "pass1234", "操作员42", "dispatcher", 1));
        assertEquals(42L, created.id());
        assertEquals("DISPATCHER", created.role());
        assertEquals(List.of("TX_BEGIN", "DB_INSERT", "TX_COMMIT", "EVICT_USER:42"), timeline);
    }

    @Test
    void authLoginAuditsWithAuthenticatedUserIdAndSkipsOnFailure() {
        JwtUtil jwtUtil = new JwtUtil("utfp-test-secret-key-with-at-least-32-bytes-length", 3600000L);
        CacheAndLockService cache = new CacheAndLockService(null, false);
        AuthService authService = new AuthService(userMapper, passwordEncoder, jwtUtil, cache);

        List<String> recordedAudits = new ArrayList<>();
        AsyncAuditLogService auditService = new AsyncAuditLogService(null) {
            @Override
            public void recordAsync(Long userId, String action, String target, String clientIp) {
                recordedAudits.add(userId + "|" + action + "|" + target + "|" + clientIp);
            }
        };
        AspectJProxyFactory pf = new AspectJProxyFactory(new AuthController(authService));
        pf.setProxyTargetClass(true);
        pf.addAspect(new AuditLogAspect(auditService));
        AuthController controller = pf.getProxy();

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        req.setRemoteAddr("10.1.2.3");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        SysUser admin = new SysUser();
        admin.setId(9L);
        admin.setUsername("admin");
        admin.setRealName("系统管理员");
        admin.setRole("ADMIN");
        admin.setStatus(1);
        admin.setPasswordHash("$2a$hash");

        when(userMapper.selectOne(any())).thenReturn(admin);
        when(passwordEncoder.matches("wrong", "$2a$hash")).thenReturn(false);
        when(passwordEncoder.matches("correct", "$2a$hash")).thenReturn(true);

        // 1. Wrong password -> 401 and no audit log
        ApiResponse<LoginVO> failedResp = controller.login(new LoginRequest("admin", "wrong"));
        assertEquals(401, failedResp.getCode());
        assertTrue(recordedAudits.isEmpty());

        // 2. Valid credentials -> 200 and declarative @AuditLog captures userId=9
        ApiResponse<LoginVO> okResp = controller.login(new LoginRequest("admin", "correct"));
        assertEquals(200, okResp.getCode());
        assertNotNull(okResp.getData());
        assertNotNull(okResp.getData().token());
        assertEquals("admin", okResp.getData().user().username());
        assertEquals(9L, okResp.getData().user().id());
        assertEquals(List.of("9|LOGIN|用户登录:admin|10.1.2.3"), recordedAudits);

        // 3. Health, me, and logout return strongly-typed VOs and audit LOGOUT
        ApiResponse<HealthVO> healthResp = controller.health();
        assertEquals("UP", healthResp.getData().status());
        assertEquals("utfp-backend", healthResp.getData().service());

        when(userMapper.selectById(9L)).thenReturn(admin);
        Authentication auth = new UsernamePasswordAuthenticationToken(
                new JwtAuthFilter.LoginUser(9L, "admin", "ADMIN"), null, List.of());
        SecurityContextHolder.getContext().setAuthentication(auth);
        ApiResponse<AuthUserVO> meResp = controller.me(auth);
        assertEquals("系统管理员", meResp.getData().realName());

        MockHttpServletRequest logoutReq = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        logoutReq.setRemoteAddr("10.1.2.3");
        logoutReq.addHeader("Authorization", "Bearer " + okResp.getData().token());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(logoutReq));

        ApiResponse<LogoutVO> logoutResp = controller.logout(logoutReq, auth);
        assertTrue(logoutResp.getData().revoked());
        assertTrue(cache.isTokenBlacklisted(okResp.getData().token()));
        assertEquals(2, recordedAudits.size());
        assertEquals("9|LOGOUT|安全退出并吊销 JWT:admin|10.1.2.3", recordedAudits.get(1));
    }
}
