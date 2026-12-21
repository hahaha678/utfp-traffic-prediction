package com.utfp.traffic.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步预警事件总线：
 * 1. Redis 在线时通过 Redis Stream (utfp:stream:alerts) 持久化事件流；
 * 2. 通过 WebSocket STOMP (/topic/alerts) 实时推送到所有在线浏览器大屏与预警页面。
 */
@Service
public class AlertEventBus {
    private static final Logger log = LoggerFactory.getLogger(AlertEventBus.class);
    public static final String STREAM_KEY = "utfp:stream:alerts";
    public static final String WS_TOPIC = "/topic/alerts";

    private final CacheAndLockService cacheAndLockService;
    private final SimpMessagingTemplate messagingTemplate;
    private final AtomicLong publishedCount = new AtomicLong(0);

    public AlertEventBus(CacheAndLockService cacheAndLockService, SimpMessagingTemplate messagingTemplate) {
        this.cacheAndLockService = cacheAndLockService;
        this.messagingTemplate = messagingTemplate;
    }

    public void publishAlertEvent(String eventType, Long alertId, Long stationId, String stationName, String message) {
        CompletableFuture.runAsync(() -> {
            try {
                String now = OffsetDateTime.now().toString();
                Map<String, String> streamFields = new LinkedHashMap<>();
                streamFields.put("eventType", eventType);
                streamFields.put("alertId", String.valueOf(alertId));
                streamFields.put("stationId", String.valueOf(stationId));
                streamFields.put("stationName", stationName == null ? "" : stationName);
                streamFields.put("message", message == null ? "" : message);
                streamFields.put("timestamp", now);

                String streamRecordId = cacheAndLockService.appendStream(STREAM_KEY, streamFields);

                Map<String, Object> wsPayload = new LinkedHashMap<>();
                wsPayload.put("eventType", eventType);
                wsPayload.put("alertId", alertId);
                wsPayload.put("stationId", stationId);
                wsPayload.put("stationName", stationName);
                wsPayload.put("message", message);
                wsPayload.put("streamRecordId", streamRecordId);
                wsPayload.put("timestamp", now);

                messagingTemplate.convertAndSend(WS_TOPIC, wsPayload);
                publishedCount.incrementAndGet();
            } catch (Exception ex) {
                log.warn("异步广播预警事件失败: {}", ex.getMessage());
            }
        });
    }

    public void publishTrafficUpdated(String virtualTime, int recordsInserted, int alertsCreated) {
        CompletableFuture.runAsync(() -> {
            try {
                String now = OffsetDateTime.now().toString();
                Map<String, Object> wsPayload = new LinkedHashMap<>();
                wsPayload.put("eventType", "TRAFFIC_UPDATED");
                wsPayload.put("virtualTime", virtualTime);
                wsPayload.put("recordsInserted", recordsInserted);
                wsPayload.put("alertsCreated", alertsCreated);
                wsPayload.put("timestamp", now);

                messagingTemplate.convertAndSend(WS_TOPIC, wsPayload);
                publishedCount.incrementAndGet();
            } catch (Exception ex) {
                log.warn("异步广播实时流量刷新事件失败: {}", ex.getMessage());
            }
        });
    }

    public long getPublishedCount() {
        return publishedCount.get();
    }

    public String getTransportMode() {
        return cacheAndLockService.isRedisAvailable()
                ? "REDIS_STREAM + WEBSOCKET"
                : "LOCAL_ASYNC + WEBSOCKET";
    }
}
