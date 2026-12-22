package com.utfp.traffic.config;

import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.UserAuthCacheService;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import io.jsonwebtoken.Claims;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.util.List;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {
    private final JwtUtil jwtUtil;
    private final CacheAndLockService cacheAndLockService;
    private final SysUserMapper userMapper;
    private final UserAuthCacheService userAuthCacheService;
    private final List<String> allowedOriginPatterns;

    public WebSocketConfig(JwtUtil jwtUtil,
                           CacheAndLockService cacheAndLockService,
                           ObjectProvider<SysUserMapper> userMapperProvider) {
        this(jwtUtil, cacheAndLockService, userMapperProvider, null, SecurityConfig.DEFAULT_ALLOWED_ORIGINS);
    }

    public WebSocketConfig(JwtUtil jwtUtil,
                           CacheAndLockService cacheAndLockService,
                           ObjectProvider<SysUserMapper> userMapperProvider,
                           ObjectProvider<UserAuthCacheService> userAuthCacheProvider) {
        this(jwtUtil, cacheAndLockService, userMapperProvider, userAuthCacheProvider, SecurityConfig.DEFAULT_ALLOWED_ORIGINS);
    }

    @Autowired
    public WebSocketConfig(JwtUtil jwtUtil,
                           CacheAndLockService cacheAndLockService,
                           ObjectProvider<SysUserMapper> userMapperProvider,
                           ObjectProvider<UserAuthCacheService> userAuthCacheProvider,
                           @Value("${utfp.cors.allowed-origins:*}") String allowedOrigins) {
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
        this.userMapper = userMapperProvider != null ? userMapperProvider.getIfAvailable() : null;
        this.userAuthCacheService = userAuthCacheProvider != null ? userAuthCacheProvider.getIfAvailable() : null;
        this.allowedOriginPatterns = SecurityConfig.parseAllowedOrigins(allowedOrigins);
    }

    public static final long HEARTBEAT_INTERVAL_MS = 10_000L;

    @Bean(name = "wsHeartbeatTaskScheduler")
    public ThreadPoolTaskScheduler wsHeartbeatTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("ws-heartbeat-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setAwaitTerminationSeconds(5);
        scheduler.initialize();
        return scheduler;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic")
                .setTaskScheduler(wsHeartbeatTaskScheduler())
                .setHeartbeatValue(new long[]{HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS});
        registry.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(allowedOriginPatterns.toArray(String[]::new));
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new StompJwtChannelInterceptor(
                jwtUtil, cacheAndLockService, userMapper, userAuthCacheService));
    }

    public static class StompJwtChannelInterceptor implements ChannelInterceptor {
        private final JwtUtil jwtUtil;
        private final CacheAndLockService cacheAndLockService;
        private final SysUserMapper userMapper;
        private final UserAuthCacheService userAuthCacheService;

        public StompJwtChannelInterceptor(JwtUtil jwtUtil, CacheAndLockService cacheAndLockService) {
            this(jwtUtil, cacheAndLockService, null, null);
        }

        public StompJwtChannelInterceptor(JwtUtil jwtUtil,
                                          CacheAndLockService cacheAndLockService,
                                          SysUserMapper userMapper) {
            this(jwtUtil, cacheAndLockService, userMapper, null);
        }

        public StompJwtChannelInterceptor(JwtUtil jwtUtil,
                                          CacheAndLockService cacheAndLockService,
                                          UserAuthCacheService userAuthCacheService) {
            this(jwtUtil, cacheAndLockService, null, userAuthCacheService);
        }

        public StompJwtChannelInterceptor(JwtUtil jwtUtil,
                                          CacheAndLockService cacheAndLockService,
                                          SysUserMapper userMapper,
                                          UserAuthCacheService userAuthCacheService) {
            this.jwtUtil = jwtUtil;
            this.cacheAndLockService = cacheAndLockService;
            this.userMapper = userMapper;
            this.userAuthCacheService = userAuthCacheService;
        }

        @Override
        public Message<?> preSend(Message<?> message, MessageChannel channel) {
            StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
            if (accessor != null && StompCommand.CONNECT.equals(accessor.getCommand())) {
                String header = accessor.getFirstNativeHeader("Authorization");
                if (header == null) {
                    header = accessor.getFirstNativeHeader("authorization");
                }
                if (header == null || !header.startsWith("Bearer ")) {
                    throw new MessagingException("WebSocket 鉴权失败：缺少 Bearer Token");
                }
                String token = header.substring(7).trim();
                if (token.isEmpty()) {
                    throw new MessagingException("WebSocket 鉴权失败：Token 为空");
                }
                if (cacheAndLockService.isTokenBlacklisted(token)) {
                    throw new MessagingException("WebSocket 鉴权失败：Token 已吊销");
                }
                final Claims claims;
                try {
                    claims = jwtUtil.parseToken(token);
                } catch (Exception ex) {
                    throw new MessagingException("WebSocket 鉴权失败：Token 无效或已过期", ex);
                }

                String username = claims.getSubject();
                String role = String.valueOf(claims.get("role"));
                Long userId = ((Number) claims.get("userId")).longValue();

                if (userAuthCacheService != null) {
                    UserAuthCacheService.UserAuthSnapshot snapshot = userAuthCacheService.getUserAuth(userId);
                    if (snapshot == null || !snapshot.isActive()) {
                        throw new MessagingException("WebSocket 鉴权失败：账号不存在或已被停用");
                    }
                    if (snapshot.username() != null && !snapshot.username().isBlank()) {
                        username = snapshot.username();
                    }
                    if (snapshot.role() != null && !snapshot.role().isBlank()) {
                        role = snapshot.role();
                    }
                } else if (userMapper != null) {
                    SysUser dbUser = userMapper.selectById(userId);
                    if (dbUser == null || !Integer.valueOf(1).equals(dbUser.getStatus())) {
                        throw new MessagingException("WebSocket 鉴权失败：账号不存在或已被停用");
                    }
                    if (dbUser.getUsername() != null && !dbUser.getUsername().isBlank()) {
                        username = dbUser.getUsername();
                    }
                    if (dbUser.getRole() != null && !dbUser.getRole().isBlank()) {
                        role = dbUser.getRole();
                    }
                }

                accessor.setUser(new UsernamePasswordAuthenticationToken(
                        new JwtAuthFilter.LoginUser(userId, username, role),
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + role))
                ));
            }
            return message;
        }
    }
}
