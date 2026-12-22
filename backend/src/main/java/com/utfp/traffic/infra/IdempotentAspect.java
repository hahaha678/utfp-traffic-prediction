package com.utfp.traffic.infra;

import com.utfp.traffic.common.ConflictException;
import com.utfp.traffic.security.JwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.util.UUID;

/**
 * 全局 @Idempotent AOP 切面（优先级 Ordered.HIGHEST_PRECEDENCE + 20，位于 @RateLimit 之后）。
 * - 锁键隔离规则：utfp:idem:{userId}:{httpMethod}:{requestUri}:{headerKey}；
 * - 未携带或空白 X-Idempotency-Key 直接放行兼容旧请求；
 * - 加锁失败立即抛 ConflictException (HTTP 409)；
 * - 目标方法抛出异常时在 catch 中立即解锁允许重试，执行成功则保留锁直至 TTL 自动过期。
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class IdempotentAspect {
    public static final String HEADER_NAME = "X-Idempotency-Key";

    private final CacheAndLockService cacheAndLockService;

    public IdempotentAspect(CacheAndLockService cacheAndLockService) {
        this.cacheAndLockService = cacheAndLockService;
    }

    @Around("@annotation(idempotent)")
    public Object around(ProceedingJoinPoint pjp, Idempotent idempotent) throws Throwable {
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return pjp.proceed();
        }
        String headerKey = request.getHeader(HEADER_NAME);
        if (headerKey == null || headerKey.isBlank()) {
            return pjp.proceed();
        }

        String userId = resolveUserId();
        String httpMethod = request.getMethod() != null ? request.getMethod().toUpperCase() : "UNKNOWN";
        String requestUri = request.getRequestURI() != null ? request.getRequestURI() : "";
        String lockKey = buildLockKey(userId, httpMethod, requestUri, headerKey.trim());
        String owner = UUID.randomUUID().toString();
        Duration ttl = Duration.ofSeconds(Math.max(1, idempotent.ttlSeconds()));

        if (!cacheAndLockService.tryLock(lockKey, owner, ttl)) {
            throw new ConflictException(idempotent.message());
        }

        try {
            return pjp.proceed();
        } catch (Throwable ex) {
            cacheAndLockService.unlock(lockKey, owner);
            throw ex;
        }
    }

    static String buildLockKey(String userId, String httpMethod, String requestUri, String headerKey) {
        return "utfp:idem:" + userId + ":" + httpMethod + ":" + requestUri + ":" + headerKey;
    }

    private HttpServletRequest currentRequest() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return servletAttrs.getRequest();
        }
        return null;
    }

    private String resolveUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated()
                && auth.getPrincipal() instanceof JwtAuthFilter.LoginUser loginUser
                && loginUser.userId() != null) {
            return String.valueOf(loginUser.userId());
        }
        return "anon";
    }
}
