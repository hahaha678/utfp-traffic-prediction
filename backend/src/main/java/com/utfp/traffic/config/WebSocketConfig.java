package com.utfp.traffic.config;

import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import io.jsonwebtoken.Claims;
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

    public WebSocketConfig(JwtUtil jwtUtil, CacheAndLockService cacheAndLockService) {
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic");
        registry.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns("*");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new StompJwtChannelInterceptor(jwtUtil, cacheAndLockService));
    }

    public static class StompJwtChannelInterceptor implements ChannelInterceptor {
        private final JwtUtil jwtUtil;
        private final CacheAndLockService cacheAndLockService;

        public StompJwtChannelInterceptor(JwtUtil jwtUtil, CacheAndLockService cacheAndLockService) {
            this.jwtUtil = jwtUtil;
            this.cacheAndLockService = cacheAndLockService;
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
                try {
                    Claims claims = jwtUtil.parseToken(token);
                    String username = claims.getSubject();
                    String role = String.valueOf(claims.get("role"));
                    Long userId = ((Number) claims.get("userId")).longValue();
                    accessor.setUser(new UsernamePasswordAuthenticationToken(
                            new JwtAuthFilter.LoginUser(userId, username, role),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + role))
                    ));
                } catch (Exception ex) {
                    throw new MessagingException("WebSocket 鉴权失败：Token 无效或已过期", ex);
                }
            }
            return message;
        }
    }
}
