package com.utfp.traffic.infra;

import com.utfp.traffic.common.ConflictException;
import com.utfp.traffic.security.JwtAuthFilter;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IdempotentAspectTest {

    private CacheAndLockService cacheAndLockService;
    private IdempotentAspect aspect;

    @BeforeEach
    void setUp() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        cacheAndLockService = new CacheAndLockService(emptyProvider, false);
        aspect = new IdempotentAspect(cacheAndLockService);
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    private Idempotent annotation() throws NoSuchMethodException {
        Method m = DummyWriteEndpoint.class.getDeclaredMethod("handle");
        return m.getAnnotation(Idempotent.class);
    }

    private void setAuthUser(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        new JwtAuthFilter.LoginUser(userId, "u" + userId, "ADMIN"),
                        null,
                        List.of()
                )
        );
    }

    @Test
    void missingOrBlankHeaderSkipsIdempotencyForBackwardCompatibility() throws Throwable {
        MockHttpServletRequest req = new MockHttpServletRequest("PUT", "/api/v1/alerts/1/handle");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.proceed()).thenReturn("OK");

        assertEquals("OK", aspect.around(pjp, annotation()));
        assertEquals("OK", aspect.around(pjp, annotation()));

        req.addHeader(IdempotentAspect.HEADER_NAME, "   ");
        assertEquals("OK", aspect.around(pjp, annotation()));
        verify(pjp, times(3)).proceed();
    }

    @Test
    void duplicateKeyWithinTtlThrowsConflict409AndKeepsLockAfterSuccess() throws Throwable {
        setAuthUser(1L);
        MockHttpServletRequest req = new MockHttpServletRequest("PUT", "/api/v1/alerts/42/handle");
        req.addHeader(IdempotentAspect.HEADER_NAME, "idem-key-001");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.proceed()).thenReturn("HANDLED");

        assertEquals("HANDLED", aspect.around(pjp, annotation()));
        assertThrows(ConflictException.class, () -> aspect.around(pjp, annotation()));
        verify(pjp, times(1)).proceed();
    }

    @Test
    void exceptionReleasesLockImmediatelyAllowingRetry() throws Throwable {
        setAuthUser(1L);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/alerts/dispatch");
        req.addHeader(IdempotentAspect.HEADER_NAME, "idem-retry-001");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.proceed())
                .thenThrow(new IllegalStateException("transient error"))
                .thenReturn("SUCCESS_ON_RETRY");

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> aspect.around(pjp, annotation()));
        assertEquals("transient error", ex.getMessage());

        // 异常后锁已释放，使用相同幂等键重试应成功
        assertEquals("SUCCESS_ON_RETRY", aspect.around(pjp, annotation()));
        // 成功后锁保留至 TTL 过期，再次重复提交应抛 409
        assertThrows(ConflictException.class, () -> aspect.around(pjp, annotation()));
        verify(pjp, times(2)).proceed();
    }

    @Test
    void lockKeyIsolatesByUserIdMethodAndUri() throws Throwable {
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.proceed()).thenReturn("OK");
        Idempotent idem = annotation();

        // User 1, PUT /api/v1/alerts/1/handle
        setAuthUser(1L);
        MockHttpServletRequest req1 = new MockHttpServletRequest("PUT", "/api/v1/alerts/1/handle");
        req1.addHeader(IdempotentAspect.HEADER_NAME, "same-key");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req1));
        assertEquals("OK", aspect.around(pjp, idem));

        // User 2, same method & URI & header -> must NOT conflict
        setAuthUser(2L);
        assertEquals("OK", aspect.around(pjp, idem));

        // User 1, different URI -> must NOT conflict
        setAuthUser(1L);
        MockHttpServletRequest req2 = new MockHttpServletRequest("PUT", "/api/v1/alerts/2/handle");
        req2.addHeader(IdempotentAspect.HEADER_NAME, "same-key");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req2));
        assertEquals("OK", aspect.around(pjp, idem));

        // User 1, different HTTP method -> must NOT conflict
        MockHttpServletRequest req3 = new MockHttpServletRequest("POST", "/api/v1/alerts/1/handle");
        req3.addHeader(IdempotentAspect.HEADER_NAME, "same-key");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req3));
        assertEquals("OK", aspect.around(pjp, idem));

        verify(pjp, times(4)).proceed();
    }

    static class DummyWriteEndpoint {
        @Idempotent(ttlSeconds = 10)
        void handle() {}
    }
}
