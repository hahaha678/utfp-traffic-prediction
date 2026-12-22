package com.utfp.traffic.infra;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.utfp.traffic.config.WebSocketConfig;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserAuthCacheServiceTest {
    private static final String SECRET = "UTFP_User_Auth_Cache_Test_Secret_Key_32_Bytes!!";

    private CacheAndLockService cacheAndLockService;
    private SysUserMapper userMapper;
    private UserAuthCacheService userAuthCacheService;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        cacheAndLockService = new CacheAndLockService(emptyProvider, false);
        userMapper = mock(SysUserMapper.class);
        userAuthCacheService = new UserAuthCacheService(cacheAndLockService, userMapper, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void cachesActiveUserSnapshotAndAvoidsRepeatedDbQueries() {
        SysUser user = new SysUser();
        user.setId(10L);
        user.setUsername("dispatcher1");
        user.setRole("DISPATCHER");
        user.setStatus(1);
        when(userMapper.selectById(10L)).thenReturn(user);

        UserAuthCacheService.UserAuthSnapshot first = userAuthCacheService.getUserAuth(10L);
        UserAuthCacheService.UserAuthSnapshot second = userAuthCacheService.getUserAuth(10L);

        assertNotNull(first);
        assertEquals(10L, first.userId());
        assertEquals("dispatcher1", first.username());
        assertEquals("DISPATCHER", first.role());
        assertTrue(first.isActive());
        assertEquals(first, second);

        verify(userMapper, times(1)).selectById(10L);
    }

    @Test
    void cachesNullSentinelToPreventCachePenetration() {
        when(userMapper.selectById(999L)).thenReturn(null);

        assertNull(userAuthCacheService.getUserAuth(999L));
        assertNull(userAuthCacheService.getUserAuth(999L));
        assertNull(userAuthCacheService.getUserAuth(999L));

        assertEquals(UserAuthCacheService.NULL_SENTINEL,
                cacheAndLockService.getCache(UserAuthCacheService.cacheKey(999L)));
        verify(userMapper, times(1)).selectById(999L);
    }

    @Test
    void evictForcesImmediateReloadOnNextLookup() {
        SysUser active = new SysUser();
        active.setId(20L);
        active.setUsername("op");
        active.setRole("DISPATCHER");
        active.setStatus(1);

        SysUser disabled = new SysUser();
        disabled.setId(20L);
        disabled.setUsername("op");
        disabled.setRole("DISPATCHER");
        disabled.setStatus(0);

        when(userMapper.selectById(20L)).thenReturn(active, disabled);

        assertTrue(userAuthCacheService.getUserAuth(20L).isActive());
        userAuthCacheService.evict(20L);
        UserAuthCacheService.UserAuthSnapshot reloaded = userAuthCacheService.getUserAuth(20L);

        assertNotNull(reloaded);
        assertFalse(reloaded.isActive());
        verify(userMapper, times(2)).selectById(20L);
    }

    @Test
    void jwtAuthFilterAndWebSocketInterceptorUseUserAuthCacheZeroDbAfterWarmup() throws Exception {
        JwtUtil jwtUtil = new JwtUtil(SECRET, 24);
        SysUser active = new SysUser();
        active.setId(30L);
        active.setUsername("admin");
        active.setRole("ADMIN");
        active.setStatus(1);
        when(userMapper.selectById(30L)).thenReturn(active);

        String token = jwtUtil.generateToken(30L, "admin", "DISPATCHER");
        JwtAuthFilter filter = new JwtAuthFilter(jwtUtil, cacheAndLockService, userAuthCacheService);

        for (int i = 0; i < 3; i++) {
            SecurityContextHolder.clearContext();
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.addHeader("Authorization", "Bearer " + token);
            filter.doFilter(req, new MockHttpServletResponse(), mock(FilterChain.class));
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            assertNotNull(auth);
            assertEquals("ADMIN", ((JwtAuthFilter.LoginUser) auth.getPrincipal()).role());
        }

        // WebSocket 握手复用同一份用户缓存
        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(jwtUtil, cacheAndLockService, userAuthCacheService);
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        accessor.setLeaveMutable(true);
        accessor.addNativeHeader("Authorization", "Bearer " + token);
        Message<byte[]> connectMsg = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
        assertNotNull(interceptor.preSend(connectMsg, null));

        // 4 次鉴权（3 次 HTTP + 1 次 WS）仅查询数据库 1 次
        verify(userMapper, times(1)).selectById(30L);

        // 停用并驱逐缓存后立即拦截
        SysUser disabled = new SysUser();
        disabled.setId(30L);
        disabled.setUsername("admin");
        disabled.setRole("ADMIN");
        disabled.setStatus(0);
        when(userMapper.selectById(30L)).thenReturn(disabled);
        userAuthCacheService.evict(30L);

        assertThrows(MessagingException.class, () -> interceptor.preSend(connectMsg, null));
    }
}
