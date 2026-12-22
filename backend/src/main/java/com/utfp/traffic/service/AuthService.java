package com.utfp.traffic.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.dto.user.LoginRequest;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import com.utfp.traffic.vo.user.AuthUserVO;
import com.utfp.traffic.vo.user.HealthVO;
import com.utfp.traffic.vo.user.LoginVO;
import com.utfp.traffic.vo.user.LogoutVO;
import io.jsonwebtoken.Claims;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Date;
import java.util.List;

@Service
public class AuthService {
    private final SysUserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final CacheAndLockService cacheAndLockService;

    public AuthService(SysUserMapper userMapper,
                       PasswordEncoder passwordEncoder,
                       JwtUtil jwtUtil,
                       CacheAndLockService cacheAndLockService) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
    }

    public HealthVO health() {
        return HealthVO.from("UP", "utfp-backend");
    }

    public LoginVO login(LoginRequest req) {
        SysUser user = userMapper.selectOne(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, req.username()));
        if (user == null || Integer.valueOf(0).equals(user.getStatus())
                || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            return null;
        }
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getRole());
        // 登录成功时将已认证身份写入当前无状态请求的 SecurityContext，供 @AuditLog 切面在返回后提取 userId
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                new JwtAuthFilter.LoginUser(user.getId(), user.getUsername(), user.getRole()),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole()))
        );
        SecurityContextHolder.getContext().setAuthentication(authentication);
        return LoginVO.from(token, user);
    }

    public AuthUserVO currentUser(Long userId) {
        SysUser user = userMapper.selectById(userId);
        return AuthUserVO.from(user);
    }

    public LogoutVO logout(String authorizationHeader) {
        if (authorizationHeader != null && authorizationHeader.startsWith("Bearer ")) {
            String token = authorizationHeader.substring(7);
            Duration ttl = Duration.ofHours(1);
            try {
                Claims claims = jwtUtil.parseToken(token);
                Date exp = claims.getExpiration();
                if (exp != null) {
                    long remainMs = exp.getTime() - System.currentTimeMillis();
                    if (remainMs > 0) {
                        ttl = Duration.ofMillis(remainMs);
                    }
                }
            } catch (Exception ignored) {
                // 令牌已失效或格式异常时沿用默认黑名单 TTL
            }
            cacheAndLockService.blacklistToken(token, ttl);
        }
        return LogoutVO.from(true, cacheAndLockService.getCacheMode());
    }
}
