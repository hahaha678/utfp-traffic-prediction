package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import io.jsonwebtoken.Claims;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Date;
import java.util.Map;

@Tag(name = "1. 认证授权与健康检查", description = "JWT 登录鉴权、登出黑名单、当前用户信息及服务健康检查")
@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final SysUserMapper userMapper;
    private final SysAuditLogMapper auditLogMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final CacheAndLockService cacheAndLockService;

    public AuthController(SysUserMapper userMapper, SysAuditLogMapper auditLogMapper,
                          PasswordEncoder passwordEncoder, JwtUtil jwtUtil,
                          CacheAndLockService cacheAndLockService) {
        this.userMapper = userMapper;
        this.auditLogMapper = auditLogMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
    }

    @GetMapping("/health")
    public ApiResponse<Map<String, String>> health() {
        return ApiResponse.ok(Map.of("status", "UP", "service", "utfp-backend"));
    }

    @PostMapping("/auth/login")
    public ApiResponse<Map<String, Object>> login(@Valid @RequestBody LoginRequest req, HttpServletRequest httpReq) {
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, req.username()));
        if (user == null || user.getStatus() == 0 || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            return ApiResponse.fail(401, "用户名或密码错误");
        }
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getRole());

        SysAuditLog log = new SysAuditLog();
        log.setUserId(user.getId());
        log.setAction("LOGIN");
        log.setTarget("用户登录:" + user.getUsername());
        log.setClientIp(httpReq.getRemoteAddr());
        auditLogMapper.insert(log);

        return ApiResponse.ok(Map.of(
                "token", token,
                "user", Map.of(
                        "id", user.getId(),
                        "username", user.getUsername(),
                        "realName", user.getRealName(),
                        "role", user.getRole()
                )
        ));
    }

    @GetMapping("/auth/me")
    public ApiResponse<Map<String, Object>> me(Authentication authentication) {
        JwtAuthFilter.LoginUser principal = (JwtAuthFilter.LoginUser) authentication.getPrincipal();
        SysUser user = userMapper.selectById(principal.userId());
        return ApiResponse.ok(Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "realName", user.getRealName(),
                "role", user.getRole()
        ));
    }

    @PostMapping("/auth/logout")
    public ApiResponse<Map<String, Object>> logout(HttpServletRequest httpReq, Authentication authentication) {
        String header = httpReq.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            Duration ttl = Duration.ofHours(1);
            try {
                Claims claims = jwtUtil.parseToken(token);
                Date exp = claims.getExpiration();
                if (exp != null) {
                    long remainMs = exp.getTime() - System.currentTimeMillis();
                    if (remainMs > 0) ttl = Duration.ofMillis(remainMs);
                }
            } catch (Exception ignored) {}
            cacheAndLockService.blacklistToken(token, ttl);
        }
        if (authentication != null && authentication.getPrincipal() instanceof JwtAuthFilter.LoginUser principal) {
            SysAuditLog log = new SysAuditLog();
            log.setUserId(principal.userId());
            log.setAction("LOGOUT");
            log.setTarget("安全退出并吊销 JWT:" + principal.username());
            log.setClientIp(httpReq.getRemoteAddr());
            auditLogMapper.insert(log);
        }
        return ApiResponse.ok(Map.of("revoked", true, "cacheMode", cacheAndLockService.getCacheMode()));
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {}
}
