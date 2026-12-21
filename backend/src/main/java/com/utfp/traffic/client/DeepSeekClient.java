package com.utfp.traffic.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.utfp.traffic.ai.TrafficAiTools;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 基于 Spring AI (ChatClient + @Tool 业务查库) 与 Resilience4j (熔断 + 限流) 的 DeepSeek AI 调度副驾驶客户端。
 * - 当配置了真实 DEEPSEEK_API_KEY 时，通过 Spring AI OpenAI 兼容协议流式调用 DeepSeek，支持 @Tool 实时反查 MySQL 与多轮追问；
 * - 当未配置 Key、触发限流/熔断或断网时，自动无感降级至本地专家规则引擎，确保演示 100% 稳定。
 */
@Component
public class DeepSeekClient {
    private static final Logger log = LoggerFactory.getLogger(DeepSeekClient.class);

    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final ChatClient chatClient;
    private final TrafficAiTools trafficAiTools;
    private final CircuitBreaker circuitBreaker;
    private final RateLimiter rateLimiter;

    /** 按预警工单 ID 维护近期多轮对话记忆（最多保留 8 轮，2 小时自动过期） */
    private final Cache<Long, List<ChatTurn>> conversationMemory = Caffeine.newBuilder()
            .expireAfterAccess(2, TimeUnit.HOURS)
            .maximumSize(300)
            .build();

    /** 兼容单元测试的无 Spring 容器构造器 */
    public DeepSeekClient(String apiKey, String baseUrl, String model, ObjectMapper objectMapper) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = baseUrl;
        this.model = model;
        this.chatClient = null;
        this.trafficAiTools = null;
        this.circuitBreaker = null;
        this.rateLimiter = null;
    }

    @Autowired
    public DeepSeekClient(
            @Value("${utfp.deepseek.api-key:}") String apiKey,
            @Value("${utfp.deepseek.base-url:https://api.deepseek.com}") String baseUrl,
            @Value("${utfp.deepseek.model:deepseek-chat}") String model,
            ObjectProvider<ChatClient> chatClientProvider,
            ObjectProvider<TrafficAiTools> trafficAiToolsProvider,
            ObjectProvider<CircuitBreakerRegistry> cbRegistryProvider,
            ObjectProvider<RateLimiterRegistry> rlRegistryProvider) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = baseUrl;
        this.model = model;
        this.chatClient = chatClientProvider.getIfAvailable();
        this.trafficAiTools = trafficAiToolsProvider.getIfAvailable();
        CircuitBreakerRegistry cbReg = cbRegistryProvider.getIfAvailable();
        this.circuitBreaker = cbReg != null ? cbReg.circuitBreaker("deepseekAi") : null;
        RateLimiterRegistry rlReg = rlRegistryProvider.getIfAvailable();
        this.rateLimiter = rlReg != null ? rlReg.rateLimiter("deepseekAi") : null;
    }

    public boolean isConfigured() {
        return !apiKey.isBlank() && !"demo-local-fallback".equals(apiKey);
    }

    public String getEngineModeLabel() {
        return isConfigured() ? "Spring AI 1.0 (DeepSeek Online)" : "Spring AI 1.0 (Local Fallback)";
    }

    public String streamTrafficAdvice(
            String stationName,
            String district,
            int latestFlow,
            double latestSpeed,
            int threshold,
            String alertMsg,
            Consumer<String> onChunk,
            Consumer<String> onMode) {
        return streamTrafficAdvice(null, null, stationName, district, latestFlow, latestSpeed, threshold,
                alertMsg, "", onChunk, onMode, () -> false);
    }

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
        return streamTrafficAdvice(null, null, stationName, district, latestFlow, latestSpeed, threshold,
                alertMsg, nearbySummary, onChunk, onMode, () -> false);
    }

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
        return streamTrafficAdvice(null, null, stationName, district, latestFlow, latestSpeed, threshold,
                alertMsg, nearbySummary, onChunk, onMode, isCancelled);
    }

    /**
     * 通过 Spring AI ChatClient（挂载 @Tool 业务查询能力）流式生成交通疏导预案
     */
    public String streamTrafficAdvice(
            Long alertId,
            Long stationId,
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

        BooleanSupplier cancelCheck = isCancelled != null ? isCancelled : () -> false;
        String safeNearby = nearbySummary == null ? "" : nearbySummary.trim();

        String systemPrompt = "你是城市交管指挥中心的资深智能交通调度副驾驶。" +
                "你可以按需调用提供的业务工具查询该卡口最新指标、同区周边站点路况和历史处置案例，" +
                "请输出简洁、专业、可立即落地的中文疏导预案。";

        String userPrompt = String.format(
                "请基于以下脱敏监测数据生成《拥堵成因分析与疏导预案》（分3点：1.拥堵成因与周边关联研判 2.信号灯配时优化建议 3.警力与绕行诱导方案，总字数控制在300字内）：\n" +
                        "- 卡口 ID：%s，卡口名称：%s（%s）\n" +
                        "- 当前实时流量：%d 辆/小时（警戒阈值：%d 辆/小时）\n" +
                        "- 当前平均车速：%.1f km/h\n" +
                        "- 预警摘要：%s\n" +
                        "- 同行政区周边卡口态势：%s",
                stationId == null ? "未知" : stationId,
                stationName, district, latestFlow, threshold, latestSpeed, alertMsg,
                safeNearby.isEmpty() ? "暂无周边数据（可调用工具查询）" : safeNearby
        );

        String aiResult = tryCallSpringAi(systemPrompt, userPrompt, onChunk, onMode, cancelCheck);
        if (aiResult != null) {
            saveMemory(alertId, "生成该卡口的拥堵研判与疏导预案", aiResult);
            return aiResult;
        }

        // 降级：本地专家规则引擎
        onMode.accept("local_fallback");
        String fallbackText = buildFallbackAdvice(stationName, district, latestFlow, latestSpeed, threshold, alertMsg, safeNearby);
        emitTextInChunks(fallbackText, onChunk, cancelCheck);
        saveMemory(alertId, "生成该卡口的拥堵研判与疏导预案", fallbackText);
        return fallbackText;
    }

    /**
     * 多轮追问对话（结合该工单上下文 + 历史预案 + Spring AI @Tool 实时查库）
     */
    public String streamFollowUpChat(
            Long alertId,
            Long stationId,
            String stationName,
            String district,
            int latestFlow,
            double latestSpeed,
            int threshold,
            String existingAdvice,
            String userQuestion,
            Consumer<String> onChunk,
            Consumer<String> onMode,
            BooleanSupplier isCancelled) {

        BooleanSupplier cancelCheck = isCancelled != null ? isCancelled : () -> false;

        StringBuilder historyText = new StringBuilder();
        if (existingAdvice != null && !existingAdvice.isBlank()) {
            historyText.append("【此前已生成的疏导预案】\n").append(existingAdvice).append("\n\n");
        }
        List<ChatTurn> turns = alertId != null ? conversationMemory.getIfPresent(alertId) : null;
        if (turns != null && !turns.isEmpty()) {
            historyText.append("【近期追问记录】\n");
            for (ChatTurn t : turns) {
                historyText.append("调度员：").append(t.user()).append("\nAI副驾驶：").append(t.assistant()).append("\n");
            }
        }

        String systemPrompt = "你是城市交管指挥中心 AI 调度副驾驶，正在与值班调度员针对某条拥堵预警进行多轮研判对话。" +
                "必要时调用工具核实实时车流、周边卡口或历史案例，回答简明扼要、具备可操作性（220字内）。";

        String userPrompt = String.format(
                "当前卡口：%s（%s，卡口ID=%s），实时流量 %d 辆/h（阈值 %d），均速 %.1f km/h。\n%s\n调度员最新追问：%s",
                stationName, district, stationId, latestFlow, threshold, latestSpeed, historyText, userQuestion
        );

        String aiResult = tryCallSpringAi(systemPrompt, userPrompt, onChunk, onMode, cancelCheck);
        if (aiResult != null) {
            saveMemory(alertId, userQuestion, aiResult);
            return aiResult;
        }

        onMode.accept("local_fallback");
        String fallbackAnswer = buildFallbackChatAnswer(stationName, district, latestFlow, latestSpeed, threshold, userQuestion);
        emitTextInChunks(fallbackAnswer, onChunk, cancelCheck);
        saveMemory(alertId, userQuestion, fallbackAnswer);
        return fallbackAnswer;
    }

    public List<ChatTurn> getChatHistory(Long alertId) {
        if (alertId == null) return List.of();
        List<ChatTurn> list = conversationMemory.getIfPresent(alertId);
        return list == null ? List.of() : List.copyOf(list);
    }

    private String tryCallSpringAi(
            String systemPrompt,
            String userPrompt,
            Consumer<String> onChunk,
            Consumer<String> onMode,
            BooleanSupplier cancelCheck) {

        if (!isConfigured() || chatClient == null) {
            return null;
        }

        // Resilience4j 限流保护（防止高频连点烧光 API 额度）
        if (rateLimiter != null && !rateLimiter.acquirePermission()) {
            log.warn("DeepSeek AI 触发 Resilience4j 限流保护，自动降级至本地规则引擎");
            return null;
        }
        // Resilience4j 熔断器保护
        if (circuitBreaker != null && !circuitBreaker.tryAcquirePermission()) {
            log.warn("DeepSeek AI 熔断器处于 OPEN 状态，跳过远程调用并降级至本地规则引擎");
            return null;
        }

        long startNs = System.nanoTime();
        try {
            onMode.accept("deepseek");
            var reqSpec = chatClient.prompt()
                    .system(systemPrompt)
                    .user(userPrompt);
            if (trafficAiTools != null) {
                reqSpec = reqSpec.tools(trafficAiTools);
            }

            StringBuilder full = new StringBuilder();
            Iterable<String> streamChunks = reqSpec.stream().content().toIterable();
            for (String delta : streamChunks) {
                if (cancelCheck.getAsBoolean()) break;
                if (delta != null && !delta.isEmpty()) {
                    full.append(delta);
                    onChunk.accept(delta);
                }
            }
            if (!full.isEmpty()) {
                if (circuitBreaker != null) {
                    circuitBreaker.onSuccess(System.nanoTime() - startNs, TimeUnit.NANOSECONDS);
                }
                return full.toString();
            }
            if (circuitBreaker != null) {
                circuitBreaker.onError(System.nanoTime() - startNs, TimeUnit.NANOSECONDS,
                        new IllegalStateException("Empty DeepSeek response"));
            }
        } catch (Exception ex) {
            if (circuitBreaker != null) {
                circuitBreaker.onError(System.nanoTime() - startNs, TimeUnit.NANOSECONDS, ex);
            }
            log.warn("Spring AI 调用 DeepSeek 失败，已自动降级到本地规则引擎: {}", ex.getMessage());
        }
        return null;
    }

    private void emitTextInChunks(String text, Consumer<String> onChunk, BooleanSupplier cancelCheck) {
        int step = 8;
        for (int i = 0; i < text.length(); i += step) {
            if (cancelCheck.getAsBoolean()) break;
            String chunk = text.substring(i, Math.min(i + step, text.length()));
            onChunk.accept(chunk);
            if (cancelCheck.getAsBoolean()) break;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void saveMemory(Long alertId, String userMsg, String assistantMsg) {
        if (alertId == null || assistantMsg == null || assistantMsg.isBlank()) return;
        List<ChatTurn> list = conversationMemory.get(alertId, k -> new ArrayList<>());
        synchronized (list) {
            list.add(new ChatTurn(userMsg, assistantMsg));
            while (list.size() > 8) {
                list.remove(0);
            }
        }
    }

    private String buildFallbackAdvice(String stationName, String district, int latestFlow,
                                       double latestSpeed, int threshold, String alertMsg, String safeNearby) {
        double overPct = threshold > 0 ? Math.max(0.0, (latestFlow - threshold) * 100.0 / threshold) : 0.0;
        String nearbyLine = safeNearby.isEmpty()
                ? "暂未检测到同区邻近卡口实时数据，建议同步关注上下游交叉口排队情况。"
                : "同区周边卡口实时态势：\n" + safeNearby;
        return String.format(
                "【本地规则引擎研判预案 · Spring AI 离线兜底模式】\n" +
                        "1. 拥堵成因研判：%s（%s）当前车流量 %d 辆/h（阈值 %d 辆/h，超出 %.1f%%），平均车速 %.1f km/h。%s\n%s\n" +
                        "2. 信号灯配时建议：立即启用主干道高峰绿波方案，将该卡口主拥堵方向直行绿信比上调 12%%～15%%（延长绿灯约 15 秒），同步对上游交叉口实施短时截流控量。\n" +
                        "3. 警力与信息诱导：通知%s交警中队就近派驻 2 名铁骑现场疏导瓶颈路段，优先引导车流向周边畅通路段绕行，预计 20～30 分钟内缓解排队。",
                stationName, district, latestFlow, threshold, overPct, latestSpeed, alertMsg, nearbyLine, district
        );
    }

    private String buildFallbackChatAnswer(String stationName, String district, int latestFlow,
                                           double latestSpeed, int threshold, String question) {
        String q = question == null ? "" : question;
        if (q.contains("绿灯") || q.contains("配时") || q.contains("信号")) {
            return String.format("【本地规则引擎答复】针对%s（当前 %d 辆/h，阈值 %d）：单次延长主方向绿灯建议控制在 12～18 秒以内，避免相交方向排队溢出；若连续 2 个周期均速回升至 28 km/h 以上，即可逐步恢复常态配时。",
                    stationName, latestFlow, threshold);
        }
        if (q.contains("绕行") || q.contains("分流") || q.contains("周边")) {
            return String.format("【本地规则引擎答复】%s（%s）当前均速 %.1f km/h，建议在距离路口 1～2 公里的上游可变情报板发布绕行提示，引导过境车流优先借道平行次干道分流，减轻核心交叉口压力。",
                    stationName, district, latestSpeed);
        }
        return String.format("【本地规则引擎答复】已收到关于「%s」的追问。当前 %s 流量为 %d 辆/h（阈值 %d）、均速 %.1f km/h，建议优先执行“上游适度截流 + 下游瓶颈清障 + 15分钟动态复核”策略；接入真实 DeepSeek API Key 后将启用 Spring AI @Tool 实时推理更精细方案。",
                q, stationName, latestFlow, threshold, latestSpeed);
    }

    public record ChatTurn(String user, String assistant) {}
}
