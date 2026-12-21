package com.utfp.traffic.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.SysAuditLog;
import com.utfp.traffic.entity.SysUser;
import com.utfp.traffic.mapper.SysAuditLogMapper;
import com.utfp.traffic.mapper.SysUserMapper;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.security.JwtUtil;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@Tag(name = "1. 认证授权与健康检查", description = "JWT 登录鉴权、当前用户信息及服务健康检查")
@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final SysUserMapper userMapper;
    private final SysAuditLogMapper auditLogMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;

    public AuthController(SysUserMapper userMapper, SysAuditLogMapper auditLogMapper,
                          PasswordEncoder passwordEncoder, JwtUtil jwtUtil) {
        this.userMapper = userMapper;
        this.auditLogMapper = auditLogMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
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

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {}
}
