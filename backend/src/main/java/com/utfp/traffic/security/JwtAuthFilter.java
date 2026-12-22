package com.utfp.traffic.security;

import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.UserAuthCacheService;
import com.utfp.traffic.mapper.SysUserMapper;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
public class JwtAuthFilter extends OncePerRequestFilter {
    private final JwtUtil jwtUtil;
    private final CacheAndLockService cacheAndLockService;
    private final SysUserMapper userMapper;
    private final UserAuthCacheService userAuthCacheService;

    public JwtAuthFilter(JwtUtil jwtUtil, CacheAndLockService cacheAndLockService) {
        this(jwtUtil, cacheAndLockService, (SysUserMapper) null, null);
    }

    public JwtAuthFilter(JwtUtil jwtUtil,
                         CacheAndLockService cacheAndLockService,
                         ObjectProvider<SysUserMapper> userMapperProvider) {
        this(jwtUtil, cacheAndLockService,
                userMapperProvider != null ? userMapperProvider.getIfAvailable() : null,
                null);
    }

    public JwtAuthFilter(JwtUtil jwtUtil, CacheAndLockService cacheAndLockService, SysUserMapper userMapper) {
        this(jwtUtil, cacheAndLockService, userMapper, null);
    }

    public JwtAuthFilter(JwtUtil jwtUtil,
                         CacheAndLockService cacheAndLockService,
                         UserAuthCacheService userAuthCacheService) {
        this(jwtUtil, cacheAndLockService, null, userAuthCacheService);
    }

    @Autowired
    public JwtAuthFilter(JwtUtil jwtUtil,
                         CacheAndLockService cacheAndLockService,
                         ObjectProvider<SysUserMapper> userMapperProvider,
                         ObjectProvider<UserAuthCacheService> userAuthCacheProvider) {
        this(jwtUtil, cacheAndLockService,
                userMapperProvider != null ? userMapperProvider.getIfAvailable() : null,
                userAuthCacheProvider != null ? userAuthCacheProvider.getIfAvailable() : null);
    }

    public JwtAuthFilter(JwtUtil jwtUtil,
                         CacheAndLockService cacheAndLockService,
                         SysUserMapper userMapper,
                         UserAuthCacheService userAuthCacheService) {
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
        this.userMapper = userMapper;
        this.userAuthCacheService = userAuthCacheService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            try {
                if (cacheAndLockService.isTokenBlacklisted(token)) {
                    SecurityContextHolder.clearContext();
                } else {
                    Claims claims = jwtUtil.parseToken(token);
                    String username = claims.getSubject();
                    String role = String.valueOf(claims.get("role"));
                    Long userId = ((Number) claims.get("userId")).longValue();

                    if (userAuthCacheService != null) {
                        UserAuthCacheService.UserAuthSnapshot snapshot = userAuthCacheService.getUserAuth(userId);
                        if (snapshot == null || !snapshot.isActive()) {
                            SecurityContextHolder.clearContext();
                            chain.doFilter(request, response);
                            return;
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
                            SecurityContextHolder.clearContext();
                            chain.doFilter(request, response);
                            return;
                        }
                        if (dbUser.getUsername() != null && !dbUser.getUsername().isBlank()) {
                            username = dbUser.getUsername();
                        }
                        if (dbUser.getRole() != null && !dbUser.getRole().isBlank()) {
                            role = dbUser.getRole();
                        }
                    }

                    UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                            new LoginUser(userId, username, role),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + role))
                    );
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            } catch (Exception ignored) {
                SecurityContextHolder.clearContext();
            }
        }
        chain.doFilter(request, response);
    }

    public record LoginUser(Long userId, String username, String role) {}
}
