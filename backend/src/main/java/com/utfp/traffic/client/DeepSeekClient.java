package com.utfp.traffic.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * DeepSeek API 客户端（后端托管 API Key + SSE 流式输出 + 无网本地规则降级兜底）
 */
@Component
public class DeepSeekClient {
    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DeepSeekClient(
            @Value("${utfp.deepseek.api-key:}") String apiKey,
            @Value("${utfp.deepseek.base-url:https://api.deepseek.com/v1}") String baseUrl,
            @Value("${utfp.deepseek.model:deepseek-chat}") String model,
            ObjectMapper objectMapper) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.model = model;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build();
    }

    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    /**
     * 兼容旧版调用签名
     */
    public String streamTrafficAdvice(
            String stationName,
            String district,
            int latestFlow,
            double latestSpeed,
            int threshold,
            String alertMsg,
            Consumer<String> onChunk,
            Consumer<String> onMode) {
        return streamTrafficAdvice(stationName, district, latestFlow, latestSpeed, threshold, alertMsg,
                "", onChunk, onMode, () -> false);
    }

    /**
     * 含同区域邻近卡口路况摘要的流式生成接口
     */
    public String streamTrafficAdvice(
            String stationName,
            String district,
            int latestFlow,
            double latestSpeed,
            int threshold,
            String alertMsg,
            String nearbySummary,
            Consumer<String> onChunk,
            Consumer<String> onMode) {
        return streamTrafficAdvice(stationName, district, latestFlow, latestSpeed, threshold, alertMsg,
                nearbySummary, onChunk, onMode, () -> false);
    }

    /**
     * 流式生成交通疏导预案，返回完整文本；支持邻近卡口上下文与取消信号；未配置 Key 或网络异常自动降级为本地规则模板
     */
    public String streamTrafficAdvice(
            String stationName,
            String district,
            int latestFlow,
            double latestSpeed,
            int threshold,
            String alertMsg,
            String nearbySummary,
            Consumer<String> onChunk,
            Consumer<String> onMode,
            BooleanSupplier isCancelled) {

        BooleanSupplier cancelled = isCancelled != null ? isCancelled : () -> false;
        String safeNearby = nearbySummary == null ? "" : nearbySummary.trim();

        if (isConfigured() && !cancelled.getAsBoolean()) {
            try {
                onMode.accept("deepseek");
                String nearbyPromptBlock = safeNearby.isEmpty()
                        ? "- 同区域邻近卡口态势：暂无其他同区活跃卡口实时数据"
                        : "- 同区域邻近卡口态势：\n" + safeNearby;
                String prompt = String.format(
                        "你是城市交管指挥中心的高级交通调度专家。请基于以下脱敏监测数据，用简洁专业的中文输出《拥堵成因分析与疏导预案》（分3点：1.拥堵成因研判 2.信号灯配时优化建议 3.警力与诱导分流方案，总字数控制在280字内）：\n" +
                        "- 卡口名称：%s（%s）\n- 当前实时流量：%d 辆/小时（警戒阈值：%d 辆/小时）\n- 当前平均车速：%.1f km/h\n- 预警摘要：%s\n%s",
                        stationName, district, latestFlow, threshold, latestSpeed, alertMsg, nearbyPromptBlock
                );

                Map<String, Object> payload = Map.of(
                        "model", model,
                        "stream", true,
                        "temperature", 0.4,
                        "messages", List.of(
                                Map.of("role", "system", "content", "你是严谨的城市智能交通调度副驾驶。"),
                                Map.of("role", "user", "content", prompt)
                        )
                );

                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/chat/completions"))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                        .build();

                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() == 200) {
                    StringBuilder full = new StringBuilder();
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (cancelled.getAsBoolean()) {
                                return full.toString();
                            }
                            if (!line.startsWith("data:")) continue;
                            String data = line.substring(5).trim();
                            if ("[DONE]".equals(data)) break;
                            JsonNode node = objectMapper.readTree(data);
                            String delta = node.path("choices").path(0).path("delta").path("content").asText("");
                            if (!delta.isEmpty()) {
                                full.append(delta);
                                onChunk.accept(delta);
                            }
                        }
                    }
                    if (!full.isEmpty()) {
                        return full.toString();
                    }
                }
            } catch (Exception ignored) {
                if (cancelled.getAsBoolean()) {
                    return "";
                }
                // 自动降级到本地规则引擎
            }
        }

        if (cancelled.getAsBoolean()) {
            return "";
        }

        // 本地专家规则引擎降级模式（断网或未配置 DEEPSEEK_API_KEY 时 100% 稳定运行）
        onMode.accept("local_fallback");
        double overPct = threshold > 0 ? Math.max(0.0, (latestFlow - threshold) * 100.0 / threshold) : 0.0;
        String nearbyLine = safeNearby.isEmpty()
                ? "暂未检测到同区邻近卡口实时数据，建议重点盯防上下游衔接路口。"
                : "同区邻近卡口联动态势：" + safeNearby.replace("\n", "；") + "。可优先引导车辆向畅通或低负荷邻近走廊分流。";
        String fallbackText = String.format(
                "【本地规则引擎研判预案 · 离线兜底模式】\n" +
                "1. 拥堵成因研判：%s（%s）当前车流量 %d 辆/h（阈值 %d 辆/h，超出 %.1f%%），平均车速 %.1f km/h。%s %s\n" +
                "2. 信号灯配时建议：立即启用主干道高峰绿波方案，将该卡口主拥堵方向直行绿信比上调 12%%～15%%（延长绿灯约 15 秒），同步对上游交叉口实施短时截流控量。\n" +
                "3. 警力与信息诱导：通知%s交警中队就近派驻 2 名铁骑现场疏导瓶颈路段，并在上游可变情报板及导航平台发布绕行提示，预计 20～30 分钟内缓解排队。",
                stationName, district, latestFlow, threshold, overPct, latestSpeed, alertMsg, nearbyLine, district
        );

        int step = 8;
        StringBuilder emitted = new StringBuilder();
        for (int i = 0; i < fallbackText.length(); i += step) {
            if (cancelled.getAsBoolean()) {
                return emitted.toString();
            }
            String chunk = fallbackText.substring(i, Math.min(i + step, fallbackText.length()));
            emitted.append(chunk);
            onChunk.accept(chunk);
            if (cancelled.getAsBoolean()) {
                return emitted.toString();
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return fallbackText;
    }
}
