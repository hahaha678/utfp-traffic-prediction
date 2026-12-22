package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.CacheAndLockService;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import com.utfp.traffic.service.AsyncAuditLogService;
import io.jsonwebtoken.Claims;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final AsyncAuditLogService asyncAuditLogService;

    public AuthController(SysUserMapper userMapper, SysAuditLogMapper auditLogMapper,
                          PasswordEncoder passwordEncoder, JwtUtil jwtUtil,
                          CacheAndLockService cacheAndLockService) {
        this(userMapper, auditLogMapper, passwordEncoder, jwtUtil, cacheAndLockService, null);
    }

    @Autowired
    public AuthController(SysUserMapper userMapper, SysAuditLogMapper auditLogMapper,
                          PasswordEncoder passwordEncoder, JwtUtil jwtUtil,
                          CacheAndLockService cacheAndLockService,
                          AsyncAuditLogService asyncAuditLogService) {
        this.userMapper = userMapper;
        this.auditLogMapper = auditLogMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.cacheAndLockService = cacheAndLockService;
        this.asyncAuditLogService = asyncAuditLogService;
    }

    @GetMapping("/health")
    public ApiResponse<Map<String, String>> health() {
        return ApiResponse.ok(Map.of("status", "UP", "service", "utfp-backend"));
    }

    @RateLimit(dimension = RateLimit.Dimension.IP, maxRequests = 20, windowSeconds = 60, key = "auth:login")
    @PostMapping("/auth/login")
    public ApiResponse<Map<String, Object>> login(@Valid @RequestBody LoginRequest req, HttpServletRequest httpReq) {
        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, req.username()));
        if (user == null || user.getStatus() == 0 || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            return ApiResponse.fail(401, "用户名或密码错误");
        }
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getRole());

        recordAudit(user.getId(), "LOGIN", "用户登录:" + user.getUsername(),
                httpReq != null ? httpReq.getRemoteAddr() : "unknown");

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

    @AuditLog(
            action = "LOGOUT",
            target = "'安全退出并吊销 JWT:' + #authentication.principal.username()",
            condition = "#authentication != null && #authentication.principal instanceof T(com.utfp.traffic.security.JwtAuthFilter$LoginUser)"
    )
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
        return ApiResponse.ok(Map.of("revoked", true, "cacheMode", cacheAndLockService.getCacheMode()));
    }

    private void recordAudit(Long userId, String action, String target, String clientIp) {
        if (asyncAuditLogService != null) {
            asyncAuditLogService.recordAsync(userId, action, target, clientIp);
            return;
        }
        if (auditLogMapper != null) {
            SysAuditLog audit = new SysAuditLog();
            audit.setUserId(userId);
            audit.setAction(action);
            audit.setTarget(target);
            audit.setClientIp(clientIp);
            auditLogMapper.insert(audit);
        }
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {}
}
