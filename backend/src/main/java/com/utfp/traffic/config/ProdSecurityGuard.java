package com.utfp.traffic.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * 生产环境启动安全基线校验组件。
 *
 * <p>当 {@code utfp.security.reject-default-jwt-secret=true} 或激活 {@code prod} profile 时：
 * <ul>
 *   <li>拒绝空密钥、默认演示密钥及长度不足 32 字节的弱 JWT 密钥，直接抛 {@link IllegalStateException} 阻止不安全启动；</li>
 *   <li>检测 {@code utfp.cors.allowed-origins} 是否仍包含通配符 {@code *}，并记录显式安全告警日志。</li>
 * </ul>
 */
@Component
public class ProdSecurityGuard implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(ProdSecurityGuard.class);

    public static final String DEFAULT_JWT_SECRET =
            "UTFP_Traffic_Flow_Monitoring_Secret_Key_2026_Secure!";
    public static final int MIN_JWT_SECRET_BYTES = 32;

    private final Environment environment;
    private final boolean rejectDefaultJwtSecret;
    private final String jwtSecret;
    private final String allowedOrigins;

    @Autowired
    public ProdSecurityGuard(
            Environment environment,
            @Value("${utfp.security.reject-default-jwt-secret:false}") boolean rejectDefaultJwtSecret,
            @Value("${utfp.jwt.secret:}") String jwtSecret,
            @Value("${utfp.cors.allowed-origins:*}") String allowedOrigins) {
        this.environment = environment;
        this.rejectDefaultJwtSecret = rejectDefaultJwtSecret;
        this.jwtSecret = jwtSecret;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void afterPropertiesSet() {
        validate();
    }

    public void validate() {
        boolean prodActive = isProdProfileActive();
        if (!rejectDefaultJwtSecret && !prodActive) {
            return;
        }

        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException(
                    "生产安全校验失败：utfp.jwt.secret (JWT_SECRET) 不能为空，请配置至少 32 字节的强随机密钥");
        }

        String trimmedSecret = jwtSecret.trim();
        if (DEFAULT_JWT_SECRET.equals(trimmedSecret)) {
            throw new IllegalStateException(
                    "生产安全校验失败：禁止使用默认演示 JWT_SECRET 启动生产环境，请通过环境变量注入独立随机密钥");
        }

        if (trimmedSecret.getBytes(StandardCharsets.UTF_8).length < MIN_JWT_SECRET_BYTES) {
            throw new IllegalStateException(
                    "生产安全校验失败：utfp.jwt.secret 有效长度不足 32 字节（HS256 最低安全要求），请配置更强的随机密钥");
        }

        List<String> origins = SecurityConfig.parseAllowedOrigins(allowedOrigins);
        if (origins.stream().anyMatch(origin -> origin.contains("*"))) {
            log.warn("生产安全告警：当前 utfp.cors.allowed-origins 包含通配符 {}，请通过 CORS_ALLOWED_ORIGINS 配置精确受信任的前端域名白名单",
                    origins);
        }
    }

    boolean isProdProfileActive() {
        if (environment == null) {
            return false;
        }
        return Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "prod".equalsIgnoreCase(profile.trim()));
    }
}
