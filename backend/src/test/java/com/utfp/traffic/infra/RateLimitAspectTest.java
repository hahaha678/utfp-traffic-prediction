package com.utfp.traffic.infra;

import com.utfp.traffic.common.TooManyRequestsException;
import com.utfp.traffic.security.JwtAuthFilter;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class RateLimitAspectTest {

    private MutableClock clock;
    private CacheAndLockService localCache;
    private RateLimitAspect aspect;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-21T00:00:00Z"));
        localCache = createCache(null, false);
        aspect = new RateLimitAspect(localCache, null, clock);
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    private CacheAndLockService createCache(StringRedisTemplate redis, boolean enabled) {
        ObjectProvider<StringRedisTemplate> provider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return redis; }
            @Override public StringRedisTemplate getIfAvailable() { return redis; }
            @Override public StringRedisTemplate getIfUnique() { return redis; }
            @Override public StringRedisTemplate getObject() { return redis; }
        };
        return new CacheAndLockService(provider, enabled);
    }

    private ProceedingJoinPoint mockJoinPoint(String methodName) throws Throwable {
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        Signature sig = mock(Signature.class);
        when(sig.getDeclaringType()).thenReturn(DummyEndpoints.class);
        when(sig.getName()).thenReturn(methodName);
        when(pjp.getSignature()).thenReturn(sig);
        when(pjp.proceed()).thenReturn("OK");
        return pjp;
    }

    private RateLimit annotationOn(String methodName) throws NoSuchMethodException {
        Method m = DummyEndpoints.class.getDeclaredMethod(methodName);
        return m.getAnnotation(RateLimit.class);
    }

    @Test
    void aspectOrderPrecedesIdempotentAspect() {
        Order rlOrder = RateLimitAspect.class.getAnnotation(Order.class);
        Order idemOrder = IdempotentAspect.class.getAnnotation(Order.class);
        assertNotNull(rlOrder);
        assertNotNull(idemOrder);
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 10, rlOrder.value());
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 20, idemOrder.value());
        assertTrue(rlOrder.value() < idemOrder.value());
    }

    @Test
    void localFallbackEnforcesLimitAndRollsOverAfterWindow() throws Throwable {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.0.0.5");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        RateLimit rl = annotationOn("ipEndpoint"); // 2 req / 10s
        ProceedingJoinPoint pjp = mockJoinPoint("ipEndpoint");

        assertEquals("OK", aspect.around(pjp, rl));
        assertEquals("OK", aspect.around(pjp, rl));

        clock.advanceSeconds(3);
        TooManyRequestsException ex = assertThrows(TooManyRequestsException.class, () -> aspect.around(pjp, rl));
        assertEquals(7L, ex.getRetryAfterSeconds());

        // 窗口过期后恢复放行
        clock.advanceSeconds(7);
        assertEquals("OK", aspect.around(pjp, rl));
    }

    @Test
    void ipDimensionUsesRemoteAddrStrictlyAndIgnoresSpoofedForwardedFor() throws Throwable {
        RateLimit rl = annotationOn("ipEndpoint"); // 2 req / 10s
        ProceedingJoinPoint pjp = mockJoinPoint("ipEndpoint");

        MockHttpServletRequest req1 = new MockHttpServletRequest();
        req1.setRemoteAddr("192.168.1.10");
        req1.addHeader("X-Forwarded-For", "1.1.1.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req1));
        assertEquals("OK", aspect.around(pjp, rl));

        MockHttpServletRequest req2 = new MockHttpServletRequest();
        req2.setRemoteAddr("192.168.1.10");
        req2.addHeader("X-Forwarded-For", "2.2.2.2");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req2));
        assertEquals("OK", aspect.around(pjp, rl));

        // 第 3 次即使伪造不同 X-Forwarded-For 依然命中同一 remoteAddr 限流
        MockHttpServletRequest req3 = new MockHttpServletRequest();
        req3.setRemoteAddr("192.168.1.10");
        req3.addHeader("X-Forwarded-For", "3.3.3.3");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req3));
        assertThrows(TooManyRequestsException.class, () -> aspect.around(pjp, rl));
    }

    @Test
    void userDimensionIsolatesUsersAndSupportsMultipleWindows() throws Throwable {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        RateLimit shortWin = annotationOn("userShortWindow"); // 1 req / 10s
        RateLimit longWin = annotationOn("userLongWindow");   // 2 req / 60s
        ProceedingJoinPoint pjpShort = mockJoinPoint("userShortWindow");
        ProceedingJoinPoint pjpLong = mockJoinPoint("userLongWindow");

        // User 1
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new JwtAuthFilter.LoginUser(1L, "u1", "ADMIN"), null, List.of()));
        assertEquals("OK", aspect.around(pjpShort, shortWin));
        assertThrows(TooManyRequestsException.class, () -> aspect.around(pjpShort, shortWin));

        // 同一用户的 60s 窗口接口独立计数，不受 10s 窗口影响
        assertEquals("OK", aspect.around(pjpLong, longWin));
        assertEquals("OK", aspect.around(pjpLong, longWin));
        assertThrows(TooManyRequestsException.class, () -> aspect.around(pjpLong, longWin));

        // User 2 在相同 IP 下独立计数
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new JwtAuthFilter.LoginUser(2L, "u2", "DISPATCHER"), null, List.of()));
        assertEquals("OK", aspect.around(pjpShort, shortWin));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisPathExecutesAtomicLuaScriptAndUsesReturnedTtl() throws Throwable {
        java.util.concurrent.atomic.AtomicInteger scriptCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        StringRedisTemplate redis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisCallback<T> action) {
                return (T) "PONG";
            }

            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                int call = scriptCalls.incrementAndGet();
                return (T) (call == 1 ? List.of(1L, 60L) : List.of(3L, 42L));
            }
        };

        CacheAndLockService redisCache = createCache(redis, true);
        RateLimitAspect redisAspect = new RateLimitAspect(redisCache, redis, clock);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("10.1.1.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        RateLimit rl = annotationOn("ipEndpoint"); // maxRequests = 2
        ProceedingJoinPoint pjp = mockJoinPoint("ipEndpoint");

        assertEquals("OK", redisAspect.around(pjp, rl));
        TooManyRequestsException ex = assertThrows(TooManyRequestsException.class, () -> redisAspect.around(pjp, rl));
        assertEquals(42L, ex.getRetryAfterSeconds());
        assertEquals(2, scriptCalls.get());
    }

    static class DummyEndpoints {
        @RateLimit(dimension = RateLimit.Dimension.IP, maxRequests = 2, windowSeconds = 10, key = "login")
        void ipEndpoint() {}

        @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 1, windowSeconds = 10, key = "ingest")
        void userShortWindow() {}

        @RateLimit(dimension = RateLimit.Dimension.USER, maxRequests = 2, windowSeconds = 60, key = "report")
        void userLongWindow() {}
    }

    static class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
