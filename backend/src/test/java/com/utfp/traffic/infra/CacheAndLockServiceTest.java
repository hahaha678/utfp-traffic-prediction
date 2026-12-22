package com.utfp.traffic.infra;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CacheAndLockServiceTest {

    private ObjectProvider<StringRedisTemplate> providerOf(StringRedisTemplate template) {
        return new ObjectProvider<>() {
            @Override public StringRedisTemplate getObject(Object... args) { return template; }
            @Override public StringRedisTemplate getIfAvailable() { return template; }
            @Override public StringRedisTemplate getIfUnique() { return template; }
            @Override public StringRedisTemplate getObject() { return template; }
        };
    }

    private CacheAndLockService createLocalOnlyService() {
        return new CacheAndLockService(providerOf(null), false);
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

    @Test
    void singleFlightCoalesces100ConcurrentMissesIntoSingleDbLoad() throws Exception {
        CacheAndLockService svc = createLocalOnlyService();
        int threads = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch readyLatch = new CountDownLatch(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        AtomicInteger loaderInvocations = new AtomicInteger(0);

        try {
            List<Future<String>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    readyLatch.countDown();
                    assertTrue(startLatch.await(5, TimeUnit.SECONDS));
                    return svc.getOrLoad("utfp:test:sf", Duration.ofSeconds(30), () -> {
                        loaderInvocations.incrementAndGet();
                        // 等待其余 99 个并发线程全部进入 inFlight 合并队列，避免因回源过快产生偶发抖动
                        long deadline = System.currentTimeMillis() + 3000L;
                        while (System.currentTimeMillis() < deadline) {
                            long coalesced = ((Number) svc.getMetricsSnapshot().get("singleFlightCoalesced")).longValue();
                            if (coalesced >= threads - 1) {
                                break;
                            }
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        return "{\"summary\":\"ok\"}";
                    });
                }));
            }

            assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
            startLatch.countDown();

            for (Future<String> f : futures) {
                assertEquals("{\"summary\":\"ok\"}", f.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, Object> metrics = svc.getMetricsSnapshot();
        assertEquals(1, loaderInvocations.get());
        assertEquals(1L, ((Number) metrics.get("dbLoads")).longValue());
        assertEquals(99L, ((Number) metrics.get("singleFlightCoalesced")).longValue());
        assertEquals(100L, ((Number) metrics.get("misses")).longValue());
        assertEquals(0L, ((Number) metrics.get("hits")).longValue());

        // 后续请求应直接命中缓存，不再回源
        assertEquals("{\"summary\":\"ok\"}", svc.getOrLoad("utfp:test:sf", Duration.ofSeconds(30), () -> {
            loaderInvocations.incrementAndGet();
            return "should-not-run";
        }));
        Map<String, Object> afterHit = svc.getMetricsSnapshot();
        assertEquals(1, loaderInvocations.get());
        assertEquals(1L, ((Number) afterHit.get("dbLoads")).longValue());
        assertEquals(1L, ((Number) afterHit.get("hits")).longValue());
        assertTrue(((Number) afterHit.get("hitRate")).doubleValue() > 0.0);
    }

    @Test
    void dynamicPerEntryTtlHonorsShortAndLongDurations() throws Exception {
        CacheAndLockService svc = createLocalOnlyService();
        svc.putCache("ttl:short", "v-short", Duration.ofMillis(120));
        svc.putCache("ttl:long", "v-long", Duration.ofSeconds(5));

        assertEquals("v-short", svc.getCache("ttl:short"));
        assertEquals("v-long", svc.getCache("ttl:long"));

        Thread.sleep(240);
        assertNull(svc.getCache("ttl:short"), "短 TTL 条目应在过期后失效");
        assertEquals("v-long", svc.getCache("ttl:long"), "长 TTL 条目应保持有效");
    }

    @Test
    void evictEpochPreventsStaleWriteBackDuringConcurrentLoad() throws Exception {
        CacheAndLockService svc = createLocalOnlyService();
        CountDownLatch enteredLoader = new CountDownLatch(1);
        CountDownLatch evictedLatch = new CountDownLatch(1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> loadFuture = pool.submit(() -> svc.getOrLoad("utfp:test:epoch", Duration.ofSeconds(30), () -> {
                enteredLoader.countDown();
                try {
                    assertTrue(evictedLatch.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "stale-value";
            }));

            assertTrue(enteredLoader.await(3, TimeUnit.SECONDS));
            svc.evict("utfp:test:epoch");
            evictedLatch.countDown();

            assertEquals("stale-value", loadFuture.get(3, TimeUnit.SECONDS));
            assertNull(svc.getCache("utfp:test:epoch"), "回源期间发生驱逐时禁止脏回写缓存");

            String fresh = svc.getOrLoad("utfp:test:epoch", Duration.ofSeconds(30), () -> "fresh-value");
            assertEquals("fresh-value", fresh);
            assertEquals("fresh-value", svc.getCache("utfp:test:epoch"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void evictByPrefixClearsMatchingKeysAndBumpsEpoch() {
        CacheAndLockService svc = createLocalOnlyService();
        svc.putCache("utfp:dashboard:summary", "s1", Duration.ofSeconds(30));
        svc.putCache("utfp:dashboard:map", "m1", Duration.ofSeconds(30));
        svc.putCache("utfp:other:k", "o1", Duration.ofSeconds(30));

        long epochBefore = svc.getEvictEpoch("utfp:dashboard:summary");
        svc.evictByPrefix("utfp:dashboard:");

        assertTrue(svc.getEvictEpoch("utfp:dashboard:summary") > epochBefore);
        assertNull(svc.getCache("utfp:dashboard:summary"));
        assertNull(svc.getCache("utfp:dashboard:map"));
        assertEquals("o1", svc.getCache("utfp:other:k"));
    }

    @Test
    void getOrLoadFailurePropagatesDoesNotCacheAndCleansInFlight() {
        CacheAndLockService svc = createLocalOnlyService();
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                svc.getOrLoad("utfp:test:err", Duration.ofSeconds(30), () -> {
                    throw new IllegalStateException("db timeout");
                }));
        assertEquals("db timeout", ex.getMessage());
        assertNull(svc.getCache("utfp:test:err"));

        // 异常后 inFlight 必须被清理，下次调用可正常回源
        String recovered = svc.getOrLoad("utfp:test:err", Duration.ofSeconds(30), () -> "recovered");
        assertEquals("recovered", recovered);
        assertEquals("recovered", svc.getCache("utfp:test:err"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisHealthyCachesPingAndNeverFallsBackToStaleLocalCacheOnMiss() {
        AtomicInteger pingCount = new AtomicInteger(0);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(valueOps.get("k:redis")).thenReturn("from-redis", (String) null);

        StringRedisTemplate redis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisCallback<T> action) {
                pingCount.incrementAndGet();
                return (T) "PONG";
            }

            @Override
            public ValueOperations<String, String> opsForValue() {
                return valueOps;
            }
        };

        CacheAndLockService svc = new CacheAndLockService(providerOf(redis), true);

        // 连续多次健康检查应命中 10s 缓存，仅探活 1 次
        for (int i = 0; i < 10; i++) {
            assertTrue(svc.isRedisAvailable());
        }
        assertEquals(1, pingCount.get());

        // 写入后本地与 Redis 都有值，首次读取命中 Redis
        svc.putCache("k:redis", "from-redis", Duration.ofSeconds(30));
        assertEquals("from-redis", svc.getCache("k:redis"));

        // 模拟 Redis 中该 key 已被驱逐/过期（返回 null），Redis 健康时绝不能回落读本地旧值
        assertNull(svc.getCache("k:redis"));
    }

    @Test
    void localLocksExpireAutomaticallyWithoutUnboundedRetention() throws Exception {
        CacheAndLockService svc = createLocalOnlyService();
        assertTrue(svc.tryLock("utfp:idem:short-lock", "owner-1", Duration.ofMillis(100)));
        assertFalse(svc.tryLock("utfp:idem:short-lock", "owner-2", Duration.ofMillis(100)));

        Thread.sleep(220);
        // TTL 到期后即使从未手动 unlock，也应自动失效并允许新持有者加锁
        assertTrue(svc.tryLock("utfp:idem:short-lock", "owner-2", Duration.ofSeconds(5)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisUnlockUsesAtomicLuaScriptAndEvictByPrefixUsesScanNotKeys() {
        AtomicReference<List<String>> luaKeys = new AtomicReference<>();
        AtomicReference<Object[]> luaArgs = new AtomicReference<>();
        AtomicInteger scanInvocations = new AtomicInteger(0);
        AtomicInteger delInvocations = new AtomicInteger(0);

        List<byte[]> scannedKeys = List.of(
                "utfp:dashboard:summary".getBytes(StandardCharsets.UTF_8),
                "utfp:dashboard:map-stations".getBytes(StandardCharsets.UTF_8));
        Cursor<byte[]> cursor = new Cursor<>() {
            private int idx = 0;
            private boolean closed = false;
            @Override public CursorId getId() { return CursorId.initial(); }
            @Override public long getCursorId() { return 0L; }
            @Override public boolean isClosed() { return closed; }
            @Override public long getPosition() { return idx; }
            @Override public void close() { closed = true; }
            @Override public boolean hasNext() { return idx < scannedKeys.size(); }
            @Override public byte[] next() { return scannedKeys.get(idx++); }
        };

        RedisKeyCommands keyCommands = (RedisKeyCommands) Proxy.newProxyInstance(
                RedisKeyCommands.class.getClassLoader(),
                new Class<?>[]{RedisKeyCommands.class},
                (proxy, method, args) -> {
                    if ("scan".equals(method.getName())) {
                        scanInvocations.incrementAndGet();
                        return cursor;
                    }
                    if ("del".equals(method.getName())) {
                        delInvocations.incrementAndGet();
                        return 2L;
                    }
                    return null;
                });

        RedisConnection conn = (RedisConnection) Proxy.newProxyInstance(
                RedisConnection.class.getClassLoader(),
                new Class<?>[]{RedisConnection.class},
                (proxy, method, args) -> {
                    if ("ping".equals(method.getName())) {
                        return "PONG";
                    }
                    if ("keyCommands".equals(method.getName())) {
                        return keyCommands;
                    }
                    return null;
                });

        StringRedisTemplate redis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisCallback<T> action) {
                return action.doInRedis(conn);
            }

            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                luaKeys.set(keys);
                luaArgs.set(args);
                return (T) Long.valueOf(1L);
            }
        };

        CacheAndLockService svc = new CacheAndLockService(providerOf(redis), true);
        svc.unlock("utfp:lock:alert-dispatch:1", "owner-uuid-1");
        assertEquals(List.of("utfp:lock:alert-dispatch:1"), luaKeys.get());
        assertNotNull(luaArgs.get());
        assertEquals("owner-uuid-1", luaArgs.get()[0]);

        svc.evictByPrefix("utfp:dashboard:");
        assertEquals(1, scanInvocations.get(), "Redis 前缀驱逐应使用非阻塞 SCAN 而非 KEYS");
        assertEquals(1, delInvocations.get(), "SCAN 匹配到的键应批量删除");
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendStreamUsesApproximateMaxLen10000ByDefaultAndSupportsCustomMaxLen() {
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(streamOps.add(any(MapRecord.class), any(RedisStreamCommands.XAddOptions.class)))
                .thenReturn(RecordId.of("1700000000000-0"));

        StringRedisTemplate redis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisCallback<T> action) {
                return (T) "PONG";
            }

            @Override
            public StreamOperations<String, Object, Object> opsForStream() {
                return streamOps;
            }
        };

        CacheAndLockService svc = new CacheAndLockService(providerOf(redis), true);
        Map<String, String> fields = Map.of("eventType", "ALERT_CREATED", "alertId", "101");

        String recordId = svc.appendStream(AlertEventBus.STREAM_KEY, fields);
        assertEquals("1700000000000-0", recordId);

        ArgumentCaptor<MapRecord<String, Object, Object>> recordCaptor = ArgumentCaptor.forClass(MapRecord.class);
        ArgumentCaptor<RedisStreamCommands.XAddOptions> optionsCaptor =
                ArgumentCaptor.forClass(RedisStreamCommands.XAddOptions.class);
        verify(streamOps).add(recordCaptor.capture(), optionsCaptor.capture());

        assertEquals(AlertEventBus.STREAM_KEY, recordCaptor.getValue().getStream());
        RedisStreamCommands.XAddOptions defaultOptions = optionsCaptor.getValue();
        assertTrue(defaultOptions.hasMaxlen());
        assertEquals(CacheAndLockService.DEFAULT_STREAM_MAX_LEN, defaultOptions.getMaxlen());
        assertEquals(10_000L, defaultOptions.getMaxlen());
        assertTrue(defaultOptions.isApproximateTrimming());

        // 显式指定 maxLen 与非正数回落默认值均携带 approximateTrimming=true
        svc.appendStream(AlertEventBus.STREAM_KEY, fields, 2048L);
        svc.appendStream(AlertEventBus.STREAM_KEY, fields, 0L);

        ArgumentCaptor<RedisStreamCommands.XAddOptions> allOptionsCaptor =
                ArgumentCaptor.forClass(RedisStreamCommands.XAddOptions.class);
        verify(streamOps, times(3)).add(any(MapRecord.class), allOptionsCaptor.capture());
        List<RedisStreamCommands.XAddOptions> captured = allOptionsCaptor.getAllValues();
        assertEquals(2048L, captured.get(1).getMaxlen());
        assertTrue(captured.get(1).isApproximateTrimming());
        assertEquals(10_000L, captured.get(2).getMaxlen());
        assertTrue(captured.get(2).isApproximateTrimming());
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendStreamDegradesGracefullyWithoutThrowingWhenOfflineOrRedisErrors() {
        CacheAndLockService localOnly = createLocalOnlyService();
        assertNull(localOnly.appendStream(AlertEventBus.STREAM_KEY, Map.of("eventType", "ALERT_CREATED")));

        StreamOperations<String, Object, Object> failingStreamOps = mock(StreamOperations.class);
        when(failingStreamOps.add(any(MapRecord.class), any(RedisStreamCommands.XAddOptions.class)))
                .thenThrow(new RuntimeException("redis stream write failed"));

        StringRedisTemplate redis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisCallback<T> action) {
                return (T) "PONG";
            }

            @Override
            public StreamOperations<String, Object, Object> opsForStream() {
                return failingStreamOps;
            }
        };

        CacheAndLockService svc = new CacheAndLockService(providerOf(redis), true);
        assertDoesNotThrow(() -> {
            String result = svc.appendStream(AlertEventBus.STREAM_KEY, Map.of("eventType", "ALERT_CREATED"));
            assertNull(result);
        });
        assertFalse(svc.isRedisAvailable(), "Stream 写入异常后应立即标记 Redis 降级进入冷却期");
    }
}
