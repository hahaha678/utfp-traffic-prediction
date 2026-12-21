package com.utfp.traffic.infra;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class CacheAndLockServiceTest {

    private CacheAndLockService createLocalOnlyService() {
        ObjectProvider<StringRedisTemplate> emptyProvider = new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return null; }
            @Override public StringRedisTemplate getIfAvailable() { return null; }
            @Override public StringRedisTemplate getIfUnique() { return null; }
            @Override public StringRedisTemplate getObject() { return null; }
        };
        return new CacheAndLockService(emptyProvider, false);
    }

    @Test
    void localFallbackCacheAndBlacklistWork() {
        CacheAndLockService svc = createLocalOnlyService();
        assertEquals("CAFFEINE_FALLBACK", svc.getCacheMode());

        svc.putCache("k1", "{\"ok\":true}", Duration.ofSeconds(30));
        assertEquals("{\"ok\":true}", svc.getCache("k1"));
        svc.evictCache("k1");
        assertNull(svc.getCache("k1"));

        assertFalse(svc.isTokenBlacklisted("tok-1"));
        svc.blacklistToken("tok-1", Duration.ofMinutes(10));
        assertTrue(svc.isTokenBlacklisted("tok-1"));
    }

    @Test
    void localFallbackLockPreventsConcurrentAcquire() {
        CacheAndLockService svc = createLocalOnlyService();
        assertTrue(svc.tryLock("lock:st:1", "ownerA", Duration.ofSeconds(5)));
        assertFalse(svc.tryLock("lock:st:1", "ownerB", Duration.ofSeconds(5)));
        svc.unlock("lock:st:1", "ownerB"); // 非持有者不可误删
        assertFalse(svc.tryLock("lock:st:1", "ownerB", Duration.ofSeconds(5)));
        svc.unlock("lock:st:1", "ownerA");
        assertTrue(svc.tryLock("lock:st:1", "ownerB", Duration.ofSeconds(5)));
    }
}
