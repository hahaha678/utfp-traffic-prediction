package com.utfp.traffic.infra;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.utfp.traffic.common.TooManyRequestsException;
import com.utfp.traffic.security.JwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Clock;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 全局 @RateLimit AOP 切面（优先级 Ordered.HIGHEST_PRECEDENCE + 10，位于 @Idempotent 之前）。
 * - Redis 在线时执行原子 Lua 脚本 INCR + EXPIRE 返回 {count, ttl}；
 * - Redis 不可用时降级为有界 Caffeine（maximumSize=10_000）多窗口计数器。
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitAspect {
    private static final Logger log = LoggerFactory.getLogger(RateLimitAspect.class);

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> RATE_LIMIT_LUA_SCRIPT;

    static {
        RATE_LIMIT_LUA_SCRIPT = new DefaultRedisScript<>();
        RATE_LIMIT_LUA_SCRIPT.setScriptText(
                "local current = redis.call('INCR', KEYS[1])\n" +
                "if current == 1 then\n" +
                "    redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))\n" +
                "end\n" +
                "local ttl = redis.call('TTL', KEYS[1])\n" +
                "if ttl < 0 then\n" +
                "    redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))\n" +
                "    ttl = tonumber(ARGV[1])\n" +
                "end\n" +
                "return {current, ttl}"
        );
        RATE_LIMIT_LUA_SCRIPT.setResultType(List.class);
    }

    private final CacheAndLockService cacheAndLockService;
    private final StringRedisTemplate redisTemplate;
    private final Clock clock;

    private final Cache<String, WindowState> localWindows = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterAccess(10, TimeUnit.MINUTES)
            .build();

    @Autowired
    public RateLimitAspect(CacheAndLockService cacheAndLockService,
                           ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(cacheAndLockService,
                redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                Clock.systemUTC());
    }

    public RateLimitAspect(CacheAndLockService cacheAndLockService, StringRedisTemplate redisTemplate) {
        this(cacheAndLockService, redisTemplate, Clock.systemUTC());
    }

    RateLimitAspect(CacheAndLockService cacheAndLockService, StringRedisTemplate redisTemplate, Clock clock) {
        this.cacheAndLockService = cacheAndLockService;
        this.redisTemplate = redisTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint pjp, RateLimit rateLimit) throws Throwable {
        int maxRequests = Math.max(1, rateLimit.maxRequests());
        int windowSeconds = Math.max(1, rateLimit.windowSeconds());
        String routeKey = resolveRouteKey(pjp, rateLimit);
        String identity = resolveIdentity(rateLimit.dimension());
        String fullKey = "utfp:rl:" + routeKey + ":" + identity + ":" + windowSeconds;

        boolean checkedInRedis = false;
        if (redisTemplate != null && cacheAndLockService != null && cacheAndLockService.isRedisAvailable()) {
            try {
                List<?> result = redisTemplate.execute(
                        RATE_LIMIT_LUA_SCRIPT,
                        Collections.singletonList(fullKey),
                        String.valueOf(windowSeconds)
                );
                if (result != null && result.size() >= 2
                        && result.get(0) instanceof Number countNum
                        && result.get(1) instanceof Number ttlNum) {
                    checkedInRedis = true;
                    long count = countNum.longValue();
                    long ttl = Math.max(1L, ttlNum.longValue());
                    if (count > maxRequests) {
                        throw new TooManyRequestsException(rateLimit.message(), ttl);
                    }
                }
            } catch (TooManyRequestsException ex) {
                throw ex;
            } catch (Exception ex) {
                log.debug("Redis 限流脚本执行失败，降级本地 Caffeine 窗口计数: {}", ex.getMessage());
            }
        }

        if (!checkedInRedis) {
            checkLocalWindow(fullKey, maxRequests, windowSeconds, rateLimit.message());
        }

        return pjp.proceed();
    }

    private void checkLocalWindow(String fullKey, int maxRequests, int windowSeconds, String message) {
        long now = clock.millis();
        long windowMs = windowSeconds * 1000L;
        WindowState state = localWindows.get(fullKey, k -> new WindowState(now));
        boolean exceeded = false;
        long retryAfterSeconds = 1L;

        synchronized (state) {
            if (now - state.windowStartMs >= windowMs) {
                state.windowStartMs = now;
                state.count = 0;
            }
            state.count++;
            if (state.count > maxRequests) {
                exceeded = true;
                long remainingMs = windowMs - (now - state.windowStartMs);
                retryAfterSeconds = Math.max(1L, (remainingMs + 999L) / 1000L);
            }
        }

        if (exceeded) {
            throw new TooManyRequestsException(message, retryAfterSeconds);
        }
    }

    private String resolveRouteKey(ProceedingJoinPoint pjp, RateLimit rateLimit) {
        if (rateLimit.key() != null && !rateLimit.key().isBlank()) {
            return rateLimit.key().trim();
        }
        return pjp.getSignature().getDeclaringType().getSimpleName() + "." + pjp.getSignature().getName();
    }

    private String resolveIdentity(RateLimit.Dimension dimension) {
        if (dimension == RateLimit.Dimension.USER) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()
                    && auth.getPrincipal() instanceof JwtAuthFilter.LoginUser loginUser
                    && loginUser.userId() != null) {
                return "u:" + loginUser.userId();
            }
        }
        // R8: IP 维度严格取 request.getRemoteAddr()，禁止信任可伪造的 X-Forwarded-For
        return "ip:" + resolveRemoteAddr();
    }

    private String resolveRemoteAddr() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            HttpServletRequest request = servletAttrs.getRequest();
            if (request != null && request.getRemoteAddr() != null && !request.getRemoteAddr().isBlank()) {
                return request.getRemoteAddr().trim();
            }
        }
        return "unknown";
    }

    static final class WindowState {
        long windowStartMs;
        int count;

        WindowState(long windowStartMs) {
            this.windowStartMs = windowStartMs;
            this.count = 0;
        }
    }
}
