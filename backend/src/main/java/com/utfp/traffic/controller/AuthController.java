package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.dto.user.LoginRequest;
import com.utfp.traffic.infra.AuditLog;
import com.utfp.traffic.infra.RateLimit;
import com.utfp.traffic.security.JwtAuthFilter;
import com.utfp.traffic.service.AuthService;
import com.utfp.traffic.vo.user.AuthUserVO;
import com.utfp.traffic.vo.user.HealthVO;
import com.utfp.traffic.vo.user.LoginVO;
import com.utfp.traffic.vo.user.LogoutVO;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@Tag(name = "1. 认证授权与健康检查", description = "JWT 登录鉴权、登出黑名单、当前用户信息及服务健康检查")
@RestController
@RequestMapping("/api/v1")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @GetMapping("/health")
    public ApiResponse<HealthVO> health() {
        return ApiResponse.ok(authService.health());
    }

    @RateLimit(dimension = RateLimit.Dimension.IP, maxRequests = 20, windowSeconds = 60, key = "auth:login")
    @AuditLog(
            action = "LOGIN",
            target = "'用户登录:' + #result.data.user().username()",
            condition = "#result.data != null && #result.data.user() != null"
    )
    @PostMapping("/auth/login")
    public ApiResponse<LoginVO> login(@Valid @RequestBody LoginRequest req) {
        LoginVO loginVO = authService.login(req);
        if (loginVO == null) {
            return ApiResponse.fail(401, "用户名或密码错误");
        }
        return ApiResponse.ok(loginVO);
    }

    @GetMapping("/auth/me")
    public ApiResponse<AuthUserVO> me(Authentication authentication) {
        JwtAuthFilter.LoginUser principal = (JwtAuthFilter.LoginUser) authentication.getPrincipal();
        AuthUserVO user = authService.currentUser(principal.userId());
        if (user == null) {
            return ApiResponse.fail(404, "用户不存在");
        }
        return ApiResponse.ok(user);
    }

    @AuditLog(
            action = "LOGOUT",
            target = "'安全退出并吊销 JWT:' + #authentication.principal.username()",
            condition = "#authentication != null && #authentication.principal instanceof T(com.utfp.traffic.security.JwtAuthFilter$LoginUser)"
    )
    @PostMapping("/auth/logout")
    public ApiResponse<LogoutVO> logout(HttpServletRequest httpReq, Authentication authentication) {
        String header = httpReq != null ? httpReq.getHeader("Authorization") : null;
        return ApiResponse.ok(authService.logout(header));
    }
}
