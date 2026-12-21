package com.utfp.traffic.security;

import com.utfp.traffic.infra.CacheAndLockService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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

    public JwtAuthFilter(JwtUtil jwtUtil, CacheAndLockService cacheAndLockService) {
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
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
