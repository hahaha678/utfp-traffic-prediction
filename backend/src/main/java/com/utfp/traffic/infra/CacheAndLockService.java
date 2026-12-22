package com.utfp.traffic.infra;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 统一缓存、JWT 黑名单、分布式防重锁与 Redis Stream 基础设施服务。
 * 支持：
 * 1. Redis / Caffeine 双模自适应降级（Caffeine 按条动态 TTL）；
 * 2. Redis 在线健康态缓存（10s）+ 离线冷却（15s）+ CAS 单线程探活，Redis 健康时不回落读本地旧缓存；
 * 3. inFlight SingleFlight 击穿合并 + evictEpoch 防脏回写 + baseTtl ± 20% 随机抖动防雪崩；
 * 4. 实时缓存命中率与 SingleFlight 合并观测指标。
 */
@Service
public class CacheAndLockService {
    private static final Logger log = LoggerFactory.getLogger(CacheAndLockService.class);
    private static final long REDIS_HEALTHY_CACHE_MS = 10_000L;
    private static final long REDIS_RETRY_COOLDOWN_MS = 15_000L;
    private static final long SINGLE_FLIGHT_TIMEOUT_SECONDS = 5L;
    public static final long DEFAULT_STREAM_MAX_LEN = 10_000L;
    private static final DefaultRedisScript<Long> UNLOCK_LUA_SCRIPT;

    static {
        UNLOCK_LUA_SCRIPT = new DefaultRedisScript<>();
        UNLOCK_LUA_SCRIPT.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] then " +
                "return redis.call('del', KEYS[1]) " +
                "else return 0 end"
        );
        UNLOCK_LUA_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redisTemplate;
    private final boolean redisEnabled;
    private volatile long lastRedisCheckMs = 0L;
    private volatile long lastRedisFailureMs = 0L;
    private volatile boolean lastRedisHealthy = false;
    private final AtomicBoolean probing = new AtomicBoolean(false);

    private final Cache<String, CacheEntry> localDataCache = Caffeine.newBuilder()
            .expireAfter(new Expiry<String, CacheEntry>() {
                @Override
                public long expireAfterCreate(String key, CacheEntry entry, long currentTime) {
                    return entry.ttlNanos();
                }

                @Override
                public long expireAfterUpdate(String key, CacheEntry entry, long currentTime, long currentDuration) {
                    return entry.ttlNanos();
                }

                @Override
                public long expireAfterRead(String key, CacheEntry entry, long currentTime, long currentDuration) {
                    return currentDuration;
                }
            })
            .maximumSize(2000)
            .build();

    private final Cache<String, Boolean> localJwtBlacklist = Caffeine.newBuilder()
            .expireAfterWrite(24, TimeUnit.HOURS)
            .maximumSize(2000)
            .build();

    private final Cache<String, LockEntry> localLocks = Caffeine.newBuilder()
            .expireAfter(new Expiry<String, LockEntry>() {
                @Override
                public long expireAfterCreate(String key, LockEntry entry, long currentTime) {
                    return entry.ttlNanos();
                }

                @Override
                public long expireAfterUpdate(String key, LockEntry entry, long currentTime, long currentDuration) {
                    return entry.ttlNanos();
                }

                @Override
                public long expireAfterRead(String key, LockEntry entry, long currentTime, long currentDuration) {
                    return currentDuration;
                }
            })
            .maximumSize(20_000)
            .build();

    private final ConcurrentHashMap<String, CompletableFuture<String>> inFlight = new ConcurrentHashMap<>();
    private final Cache<String, AtomicLong> evictEpochs = Caffeine.newBuilder()
            .expireAfterAccess(10, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .build();
    private final AtomicLong globalEvictEpoch = new AtomicLong(0L);

    private final AtomicLong cacheHits = new AtomicLong(0L);
    private final AtomicLong cacheMisses = new AtomicLong(0L);
    private final AtomicLong dbLoads = new AtomicLong(0L);
    private final AtomicLong singleFlightCoalesced = new AtomicLong(0L);

    public CacheAndLockService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            @Value("${utfp.redis.enabled:true}") boolean redisEnabled) {
        this.redisTemplate = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        this.redisEnabled = redisEnabled;
    }

    public boolean isRedisAvailable() {
        if (!redisEnabled || redisTemplate == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (lastRedisHealthy && (now - lastRedisCheckMs) < REDIS_HEALTHY_CACHE_MS) {
            return true;
        }
        if (!lastRedisHealthy && lastRedisFailureMs > 0L && (now - lastRedisFailureMs) < REDIS_RETRY_COOLDOWN_MS) {
            return false;
        }
        if (!probing.compareAndSet(false, true)) {
            return lastRedisHealthy;
        }
        try {
            String pong = redisTemplate.execute((RedisCallback<String>) conn -> conn.ping());
            boolean ok = "PONG".equalsIgnoreCase(pong);
            long checkedAt = System.currentTimeMillis();
            lastRedisCheckMs = checkedAt;
            lastRedisHealthy = ok;
            if (!ok) {
                lastRedisFailureMs = checkedAt;
            }
            return ok;
        } catch (Exception ex) {
            if (lastRedisHealthy || lastRedisFailureMs == 0L) {
                log.info("Redis 不可达，自动降级为 Caffeine 本地缓存与内存锁模式: {}", ex.getMessage());
            }
            long failedAt = System.currentTimeMillis();
            lastRedisHealthy = false;
            lastRedisCheckMs = failedAt;
            lastRedisFailureMs = failedAt;
            return false;
        } finally {
            probing.set(false);
        }
    }

    public String getCacheMode() {
        return isRedisAvailable() ? "REDIS" : "CAFFEINE_FALLBACK";
    }

    public String getCache(String key) {
        if (key == null) {
            return null;
        }
        if (isRedisAvailable()) {
            try {
                // R1: Redis 健康时严格以 Redis 为准，未命中时不回落读取可能陈旧的本地缓存
                return redisTemplate.opsForValue().get(key);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        CacheEntry entry = localDataCache.getIfPresent(key);
        return entry != null ? entry.value() : null;
    }

    public void putCache(String key, String value, Duration ttl) {
        if (key == null || value == null) {
            return;
        }
        Duration safeTtl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? Duration.ofSeconds(30) : ttl;
        long ttlNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1), safeTtl.toNanos());
        localDataCache.put(key, new CacheEntry(value, ttlNanos));
        if (isRedisAvailable()) {
            try {
                redisTemplate.opsForValue().set(key, value, safeTtl);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
    }

    /**
     * 带 SingleFlight 并发回源合并、evictEpoch 防脏回写与 TTL 随机抖动的缓存读取接口。
     */
    public String getOrLoad(String key, Duration baseTtl, Supplier<String> dbLoader) {
        if (key == null) {
            throw new IllegalArgumentException("缓存 key 不能为空");
        }
        if (dbLoader == null) {
            throw new IllegalArgumentException("dbLoader 不能为空");
        }

        String cached = getCache(key);
        if (cached != null) {
            cacheHits.incrementAndGet();
            return cached;
        }
        cacheMisses.incrementAndGet();

        CompletableFuture<String> myFuture = new CompletableFuture<>();
        CompletableFuture<String> existing = inFlight.putIfAbsent(key, myFuture);
        if (existing != null) {
            singleFlightCoalesced.incrementAndGet();
            try {
                return existing.get(SINGLE_FLIGHT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("等待缓存回源被中断: " + key, ie);
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new RuntimeException("缓存回源执行失败: " + key, cause);
            } catch (TimeoutException te) {
                throw new RuntimeException("等待缓存回源超时: " + key, te);
            }
        }

        try {
            long epochBefore = getEvictEpoch(key);
            String doubleChecked = getCache(key);
            if (doubleChecked != null) {
                // 前序线程刚好写完缓存，记为合并复用而非再次累加 cacheHits，确保 hits + misses == 总请求数
                singleFlightCoalesced.incrementAndGet();
                myFuture.complete(doubleChecked);
                return doubleChecked;
            }
            dbLoads.incrementAndGet();
            String loaded = dbLoader.get();
            if (loaded != null && getEvictEpoch(key) == epochBefore) {
                putCache(key, loaded, applyJitter(baseTtl));
            }
            myFuture.complete(loaded);
            return loaded;
        } catch (Throwable ex) {
            myFuture.completeExceptionally(ex);
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(ex);
        } finally {
            inFlight.remove(key, myFuture);
        }
    }

    public void evict(String key) {
        if (key != null) {
            evictCache(key);
        }
    }

    public void evictCache(String... keys) {
        if (keys == null) {
            return;
        }
        for (String key : keys) {
            if (key == null) {
                continue;
            }
            bumpEvictEpoch(key);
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

    public void evictByPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return;
        }
        globalEvictEpoch.incrementAndGet();
        for (String key : localDataCache.asMap().keySet()) {
            if (key.startsWith(prefix)) {
                bumpEvictEpoch(key);
                localDataCache.invalidate(key);
            }
        }
        if (isRedisAvailable()) {
            try {
                ScanOptions options = ScanOptions.scanOptions()
                        .match(prefix + "*")
                        .count(200)
                        .build();
                redisTemplate.execute((RedisCallback<Void>) connection -> {
                    List<byte[]> batch = new ArrayList<>(200);
                    try (Cursor<byte[]> cursor = connection.keyCommands().scan(options)) {
                        while (cursor.hasNext()) {
                            batch.add(cursor.next());
                            if (batch.size() >= 200) {
                                connection.keyCommands().del(batch.toArray(new byte[0][]));
                                batch.clear();
                            }
                        }
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                    if (!batch.isEmpty()) {
                        connection.keyCommands().del(batch.toArray(new byte[0][]));
                    }
                    return null;
                });
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
    }

    public long getEvictEpoch(String key) {
        AtomicLong keyEpoch = key != null ? evictEpochs.getIfPresent(key) : null;
        return globalEvictEpoch.get() + (keyEpoch != null ? keyEpoch.get() : 0L);
    }

    public long getHitCount() {
        return cacheHits.get();
    }

    public long getMissCount() {
        return cacheMisses.get();
    }

    public long getDbLoadCount() {
        return dbLoads.get();
    }

    public long getSingleFlightCoalescedCount() {
        return singleFlightCoalesced.get();
    }

    public double getHitRatePercent() {
        long hits = cacheHits.get();
        long total = hits + cacheMisses.get();
        return total > 0 ? Math.round((hits * 10000.0) / total) / 100.0 : 0.0;
    }

    public Map<String, Object> getMetricsSnapshot() {
        long hits = cacheHits.get();
        long misses = cacheMisses.get();
        long total = hits + misses;
        double hitRate = total > 0 ? Math.round((hits * 10000.0) / total) / 100.0 : 0.0;

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("hits", hits);
        snapshot.put("misses", misses);
        snapshot.put("dbLoads", dbLoads.get());
        snapshot.put("hitRate", hitRate);
        snapshot.put("singleFlightCoalesced", singleFlightCoalesced.get());
        return snapshot;
    }

    public void blacklistToken(String token, Duration ttl) {
        if (token == null || token.isBlank()) {
            return;
        }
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
        if (token == null || token.isBlank()) {
            return false;
        }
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
        if (lockKey == null || owner == null) {
            return false;
        }
        Duration safeTtl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? Duration.ofSeconds(5) : ttl;
        if (isRedisAvailable()) {
            try {
                Boolean locked = redisTemplate.opsForValue().setIfAbsent(lockKey, owner, safeTtl);
                return Boolean.TRUE.equals(locked);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        long ttlNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1), safeTtl.toNanos());
        long expireAt = Instant.now().plus(safeTtl).toEpochMilli();
        LockEntry entry = localLocks.asMap().compute(lockKey, (k, existing) -> {
            long now = System.currentTimeMillis();
            if (existing == null || existing.expireAtMs() <= now) {
                return new LockEntry(owner, expireAt, ttlNanos);
            }
            return existing;
        });
        return entry != null && owner.equals(entry.owner());
    }

    public void unlock(String lockKey, String owner) {
        if (lockKey == null || owner == null) {
            return;
        }
        localLocks.asMap().computeIfPresent(lockKey, (k, existing) -> owner.equals(existing.owner()) ? null : existing);
        if (isRedisAvailable()) {
            try {
                redisTemplate.execute(UNLOCK_LUA_SCRIPT, Collections.singletonList(lockKey), owner);
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
    }

    public String appendStream(String streamKey, Map<String, String> fields) {
        return appendStream(streamKey, fields, DEFAULT_STREAM_MAX_LEN);
    }

    public String appendStream(String streamKey, Map<String, String> fields, long maxLen) {
        if (streamKey == null || streamKey.isBlank() || fields == null || fields.isEmpty()) {
            return null;
        }
        if (isRedisAvailable()) {
            try {
                long effectiveMaxLen = maxLen > 0L ? maxLen : DEFAULT_STREAM_MAX_LEN;
                RedisStreamCommands.XAddOptions options = RedisStreamCommands.XAddOptions
                        .maxlen(effectiveMaxLen)
                        .approximateTrimming(true);
                RecordId id = redisTemplate.opsForStream().add(
                        StreamRecords.string(fields).withStreamKey(streamKey),
                        options);
                return id != null ? id.getValue() : null;
            } catch (Exception ex) {
                markRedisDown(ex);
            }
        }
        return null;
    }

    private void bumpEvictEpoch(String key) {
        evictEpochs.get(key, k -> new AtomicLong(0L)).incrementAndGet();
    }

    private Duration applyJitter(Duration baseTtl) {
        Duration safeBase = (baseTtl == null || baseTtl.isNegative() || baseTtl.isZero())
                ? Duration.ofSeconds(30)
                : baseTtl;
        double factor = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        long jitteredMs = Math.max(1000L, Math.round(safeBase.toMillis() * factor));
        return Duration.ofMillis(jitteredMs);
    }

    private void markRedisDown(Exception ex) {
        long now = System.currentTimeMillis();
        lastRedisHealthy = false;
        lastRedisCheckMs = now;
        lastRedisFailureMs = now;
        log.debug("Redis 操作失败，已回退本地模式: {}", ex.getMessage());
    }

    private record CacheEntry(String value, long ttlNanos) {}

    private record LockEntry(String owner, long expireAtMs, long ttlNanos) {}
}
