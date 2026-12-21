package com.utfp.traffic.infra;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 统一缓存、JWT 黑名单、分布式防重锁与 Redis Stream 基础设施服务。
 * 优先使用 Redis；当本机未启动 Redis 或网络异常时自动无感降级至进程内 Caffeine 缓存与本地锁，
 * 确保开发与答辩现场 100% 高可用。
 */
@Service
public class CacheAndLockService {
    private static final Logger log = LoggerFactory.getLogger(CacheAndLockService.class);
    private static final long REDIS_RETRY_COOLDOWN_MS = 15_000L;

    private final StringRedisTemplate redisTemplate;
    private final boolean redisEnabled;
    private volatile long lastRedisFailureMs = 0L;
    private volatile boolean lastRedisHealthy = false;

    private final Cache<String, String> localDataCache = Caffeine.newBuilder()
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .maximumSize(500)
            .build();

    private final Cache<String, Boolean> localJwtBlacklist = Caffeine.newBuilder()
            .expireAfterWrite(24, TimeUnit.HOURS)
            .maximumSize(2000)
            .build();

    private final ConcurrentHashMap<String, LockEntry> localLocks = new ConcurrentHashMap<>();

    public CacheAndLockService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            @Value("${utfp.redis.enabled:true}") boolean redisEnabled) {
        this.redisTemplate = redisTemplateProvider.getIfAvailable();
        this.redisEnabled = redisEnabled;
    }

    public boolean isRedisAvailable() {
        if (!redisEnabled || redisTemplate == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (lastRedisFailureMs > 0 && (now - lastRedisFailureMs) < REDIS_RETRY_COOLDOWN_MS) {
            return false;
        }
        try {
            String pong = redisTemplate.execute((RedisCallback<String>) conn -> conn.ping());
            boolean ok = "PONG".equalsIgnoreCase(pong);
            lastRedisHealthy = ok;
            if (!ok) {
                lastRedisFailureMs = now;
            }
            return ok;
        } catch (Exception ex) {
            if (lastRedisHealthy || lastRedisFailureMs == 0L) {
                log.info("Redis 不可达，自动降级为 Caffeine 本地缓存与内存锁模式: {}", ex.getMessage());
            }
            lastRedisHealthy = false;
            lastRedisFailureMs = now;
            return false;
        }
    }

    public String getCacheMode() {
        return isRedisAvailable() ? "REDIS" : "CAFFEINE_FALLBACK";
    }

    public String getCache(String key) {
        if (isRedisAvailable()) {
            try {
                String val = redisTemplate.opsForValue().get(key);
                if (val != null) return val;
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        return localDataCache.getIfPresent(key);
    }

    public void putCache(String key, String value, Duration ttl) {
        localDataCache.put(key, value);
        if (isRedisAvailable()) {
            try {
                redisTemplate.opsForValue().set(key, value, ttl);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
    }

    public void evictCache(String... keys) {
        if (keys == null) return;
        for (String key : keys) {
            localDataCache.invalidate(key);
            if (isRedisAvailable()) {
                try {
                    redisTemplate.delete(key);
                } catch (Exception ex) {
                    markRedisDown(ex);
                }
            }
        }
    }

    public void blacklistToken(String token, Duration ttl) {
        if (token == null || token.isBlank()) return;
        localJwtBlacklist.put(token, Boolean.TRUE);
        if (isRedisAvailable()) {
            try {
                Duration safeTtl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? Duration.ofHours(1) : ttl;
                redisTemplate.opsForValue().set("utfp:jwt:blacklist:" + token, "1", safeTtl);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
    }

    public boolean isTokenBlacklisted(String token) {
        if (token == null || token.isBlank()) return false;
        if (Boolean.TRUE.equals(localJwtBlacklist.getIfPresent(token))) {
            return true;
        }
        if (isRedisAvailable()) {
            try {
                return Boolean.TRUE.equals(redisTemplate.hasKey("utfp:jwt:blacklist:" + token));
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        return false;
    }

    public boolean tryLock(String lockKey, String owner, Duration ttl) {
        if (isRedisAvailable()) {
            try {
                Boolean locked = redisTemplate.opsForValue().setIfAbsent(lockKey, owner, ttl);
                return Boolean.TRUE.equals(locked);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        long expireAt = Instant.now().plus(ttl).toEpochMilli();
        LockEntry entry = localLocks.compute(lockKey, (k, existing) -> {
            long now = System.currentTimeMillis();
            if (existing == null || existing.expireAtMs() <= now) {
                return new LockEntry(owner, expireAt);
            }
            return existing;
        });
        return entry != null && owner.equals(entry.owner());
    }

    public void unlock(String lockKey, String owner) {
        localLocks.computeIfPresent(lockKey, (k, existing) -> owner.equals(existing.owner()) ? null : existing);
        if (isRedisAvailable()) {
            try {
                String val = redisTemplate.opsForValue().get(lockKey);
                if (owner.equals(val)) {
                    redisTemplate.delete(lockKey);
                }
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
    }

    public String appendStream(String streamKey, Map<String, String> fields) {
        if (isRedisAvailable()) {
            try {
                RecordId id = redisTemplate.opsForStream().add(StreamRecords.string(fields).withStreamKey(streamKey));
                return id != null ? id.getValue() : null;
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        return null;
    }

    private void markRedisDown(Exception ex) {
        lastRedisHealthy = false;
        lastRedisFailureMs = System.currentTimeMillis();
        log.debug("Redis 操作失败，已回退本地模式: {}", ex.getMessage());
    }

    private record LockEntry(String owner, long expireAtMs) {}
}
