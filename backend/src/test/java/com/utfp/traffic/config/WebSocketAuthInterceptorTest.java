package com.utfp.traffic.config;

import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.core.Authentication;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class WebSocketAuthInterceptorTest {
    private static final String TEST_SECRET = "UTFP_WebSocket_Test_Secret_Key_At_Least_32_Bytes!";

    private CacheAndLockService createLocalCache() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        return new CacheAndLockService(emptyProvider, false);
    }

    private Message<byte[]> buildStompMessage(StompCommand command, String authHeader) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setLeaveMutable(true);
        if (authHeader != null) {
            accessor.addNativeHeader("Authorization", authHeader);
        }
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void connectWithoutAuthorizationHeaderIsRejected() {
        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(new JwtUtil(TEST_SECRET, 24), createLocalCache());

        Message<byte[]> msg = buildStompMessage(StompCommand.CONNECT, null);
        assertThrows(MessagingException.class, () -> interceptor.preSend(msg, null));
    }

    @Test
    void connectWithInvalidTokenIsRejected() {
        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(new JwtUtil(TEST_SECRET, 24), createLocalCache());

        Message<byte[]> msg = buildStompMessage(StompCommand.CONNECT, "Bearer invalid.jwt.token");
        assertThrows(MessagingException.class, () -> interceptor.preSend(msg, null));
    }

    @Test
    void connectWithBlacklistedTokenIsRejected() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 24);
        CacheAndLockService cache = createLocalCache();
        String token = jwtUtil.generateToken(2L, "dispatcher", "DISPATCHER");
        cache.blacklistToken(token, Duration.ofMinutes(30));

        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(jwtUtil, cache);

        Message<byte[]> msg = buildStompMessage(StompCommand.CONNECT, "Bearer " + token);
        assertThrows(MessagingException.class, () -> interceptor.preSend(msg, null));
    }

    @Test
    void connectWithValidTokenSetsAuthenticatedUser() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 24);
        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(jwtUtil, createLocalCache());
        String token = jwtUtil.generateToken(1L, "admin", "ADMIN");

        Message<byte[]> msg = buildStompMessage(StompCommand.CONNECT, "Bearer " + token);
        Message<?> result = interceptor.preSend(msg, null);
        assertNotNull(result);

        StompHeaderAccessor outAccessor = StompHeaderAccessor.wrap(result);
        assertInstanceOf(Authentication.class, outAccessor.getUser());
        Authentication auth = (Authentication) outAccessor.getUser();
        assertInstanceOf(JwtAuthFilter.LoginUser.class, auth.getPrincipal());
        JwtAuthFilter.LoginUser user = (JwtAuthFilter.LoginUser) auth.getPrincipal();
        assertEquals(1L, user.userId());
        assertEquals("admin", user.username());
        assertEquals("ADMIN", user.role());
    }

    @Test
    void subscribeFramePassesThroughWithoutAuthorizationHeader() {
        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(new JwtUtil(TEST_SECRET, 24), createLocalCache());

        Message<byte[]> msg = buildStompMessage(StompCommand.SUBSCRIBE, null);
        assertSame(msg, interceptor.preSend(msg, null));
    }

    @Test
    void connectWithDisabledDatabaseUserIsRejected() {
        JwtUtil jwtUtil = new JwtUtil(TEST_SECRET, 24);
        SysUserMapper userMapper = org.mockito.Mockito.mock(SysUserMapper.class);
        SysUser disabled = new SysUser();
        disabled.setId(2L);
        disabled.setUsername("dispatcher");
        disabled.setRole("DISPATCHER");
        disabled.setStatus(0);
        org.mockito.Mockito.when(userMapper.selectById(2L)).thenReturn(disabled);

        WebSocketConfig.StompJwtChannelInterceptor interceptor =
                new WebSocketConfig.StompJwtChannelInterceptor(jwtUtil, createLocalCache(), userMapper);
        String token = jwtUtil.generateToken(2L, "dispatcher", "DISPATCHER");

        Message<byte[]> msg = buildStompMessage(StompCommand.CONNECT, "Bearer " + token);
        assertThrows(MessagingException.class, () -> interceptor.preSend(msg, null));
    }
}
