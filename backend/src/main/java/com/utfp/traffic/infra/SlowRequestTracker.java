package com.utfp.traffic.infra;

import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 慢请求环形追踪器：保留最近 20 条慢接口记录与累计计数。
 * 遵循 S11：仅保存脱敏后的 requestURI，绝不保存 queryString。
 */
@Component
public class SlowRequestTracker {
    public static final int MAX_RECENT = 20;

    private final AtomicLong totalSlowCount = new AtomicLong(0L);
    private final Deque<SlowRequestRecord> recent = new ArrayDeque<>(MAX_RECENT);

    public record SlowRequestRecord(
            String traceId,
            String method,
            String uri,
            int status,
            long elapsedMs,
            String timestamp
    ) {}

    public void record(String traceId, String method, String uri, int status, long elapsedMs) {
        String safeUri = sanitizeUri(uri);
        String safeMethod = (method == null || method.isBlank()) ? "UNKNOWN" : method.trim().toUpperCase();
        String safeTraceId = (traceId == null) ? "" : traceId;
        SlowRequestRecord entry = new SlowRequestRecord(
                safeTraceId,
                safeMethod,
                safeUri,
                status,
                Math.max(0L, elapsedMs),
                OffsetDateTime.now().toString()
        );
        totalSlowCount.incrementAndGet();
        synchronized (recent) {
            recent.addFirst(entry);
            while (recent.size() > MAX_RECENT) {
                recent.removeLast();
            }
        }
    }

    /**
     * 零分配轻量数值 Getter，供 Micrometer Gauge / FunctionCounter 直接绑定。
     */
    public long getSlowRequestTotalCount() {
        return totalSlowCount.get();
    }

    /**
     * 返回最近慢请求列表（按最新优先，最多 20 条）。
     */
    public List<SlowRequestRecord> getRecentSlowRequests() {
        synchronized (recent) {
            return List.copyOf(recent);
        }
    }

    private String sanitizeUri(String uri) {
        if (uri == null || uri.isBlank()) {
            return "";
        }
        int queryIdx = uri.indexOf('?');
        return queryIdx >= 0 ? uri.substring(0, queryIdx) : uri;
    }
}
