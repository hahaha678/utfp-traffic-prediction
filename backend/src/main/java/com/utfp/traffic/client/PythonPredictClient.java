package com.utfp.traffic.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Python FastAPI 短时预测微服务客户端。
 *
 * <p>基于 Spring Boot 3.4 {@link RestClient}（统一超时配置与 {@code X-Trace-Id} 透传拦截器）
 * 与 Resilience4j 声明式 {@link CircuitBreaker}，在异常、非 200 响应、空序列或熔断开启时自动路由至
 * {@link LocalFallbackPredictor}。</p>
 */
@Component
public class PythonPredictClient {
    private static final Logger log = LoggerFactory.getLogger(PythonPredictClient.class);
    public static final String CIRCUIT_BREAKER_NAME = "pythonPredict";

    private final ObjectMapper objectMapper;
    private final LocalFallbackPredictor localFallbackPredictor;
    private final RestClient restClient;

    /** 兼容单元测试的 3 参数构造器 */
    public PythonPredictClient(String serviceUrl, int timeoutMs, ObjectMapper objectMapper) {
        this(serviceUrl, timeoutMs, objectMapper, new LocalFallbackPredictor());
    }

    @Autowired
    public PythonPredictClient(
            @Value("${utfp.predict-service.url:http://127.0.0.1:8001}") String serviceUrl,
            @Value("${utfp.predict-service.timeout-ms:5000}") int timeoutMs,
            ObjectMapper objectMapper,
            LocalFallbackPredictor localFallbackPredictor) {
        this(objectMapper, localFallbackPredictor, buildRestClient(normalizeBaseUrl(serviceUrl), timeoutMs));
    }

    PythonPredictClient(ObjectMapper objectMapper,
                        LocalFallbackPredictor localFallbackPredictor,
                        RestClient restClient) {
        this.objectMapper = objectMapper;
        this.localFallbackPredictor = localFallbackPredictor;
        this.restClient = restClient;
    }

    @CircuitBreaker(name = CIRCUIT_BREAKER_NAME, fallbackMethod = "predictFallback")
    public PredictResult predict(Long stationId,
                                 String modelName,
                                 int horizonSteps,
                                 List<Map<String, Object>> history) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("station_id", stationId);
        body.put("model_name", modelName);
        body.put("horizon_steps", horizonSteps);
        body.put("history", history);

        JsonNode root = postJson("/predict/short-term", body);
        List<Map<String, Object>> series = parseSeries(root.path("predicted_series"));
        if (series.isEmpty()) {
            throw new IllegalStateException("Python /predict/short-term returned empty predicted_series");
        }
        JsonNode m = root.path("metrics");
        return new PredictResult(
                root.path("model_used").asText(modelName),
                series,
                m.path("mae").asDouble(),
                m.path("rmse").asDouble(),
                m.path("mape").asDouble(),
                false
        );
    }

    /**
     * 调用 Python 微服务进行双模型（MLP_NN vs EWMA）对比预测；受 Resilience4j 声明式熔断保护，
     * 异常、非 200、空序列或超时自动路由至 Java 本地降级实现。
     */
    @CircuitBreaker(name = CIRCUIT_BREAKER_NAME, fallbackMethod = "predictCompareFallback")
    public CompareResult predictCompare(Long stationId,
                                        int horizonSteps,
                                        List<Map<String, Object>> history,
                                        List<Double> neighborFlows) {
        long startNs = System.nanoTime();
        List<Double> safeNeighbors = neighborFlows == null ? List.of() : neighborFlows;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("station_id", stationId);
        body.put("horizon_steps", horizonSteps);
        body.put("history", history);
        body.put("neighbor_flows", safeNeighbors);

        JsonNode root = postJson("/predict/compare", body);
        ModelOutput mlp = parseModelOutput(root.path("mlp_nn"));
        ModelOutput ewma = parseModelOutput(root.path("ewma"));
        if (mlp.predictedSeries().isEmpty() || ewma.predictedSeries().isEmpty()) {
            throw new IllegalStateException("Python /predict/compare returned empty predicted_series");
        }
        int elapsedMs = root.path("elapsed_ms").asInt((int) ((System.nanoTime() - startNs) / 1_000_000L));
        return new CompareResult(mlp, ewma, false, elapsedMs);
    }

    /**
     * 调用 Python 微服务进行三模型（ST_GRU vs MLP_NN vs EWMA）对比预测；
     * 受 Resilience4j 声明式熔断保护，异常、非 200、空序列或超时自动路由至 Java 本地降级实现。
     * 注意：Python 正常返回但内部将 st_gru 回退为 MLP_NN/EWMA 时，fallback 仍为 false。
     */
    @CircuitBreaker(name = CIRCUIT_BREAKER_NAME, fallbackMethod = "predictCompareModelsFallback")
    public CompareModelsResult predictCompareModels(Long stationId,
                                                    int horizonSteps,
                                                    List<Map<String, Object>> history,
                                                    List<Double> neighborFlows) {
        long startNs = System.nanoTime();
        List<Double> safeNeighbors = neighborFlows == null ? List.of() : neighborFlows;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("station_id", stationId);
        body.put("horizon_steps", horizonSteps);
        body.put("history", history);
        body.put("neighbor_flows", safeNeighbors);

        JsonNode root = postJson("/predict/compare-models", body);
        ModelOutput stGru = parseModelOutput(root.path("st_gru"));
        ModelOutput mlp = parseModelOutput(root.path("mlp_nn"));
        ModelOutput ewma = parseModelOutput(root.path("ewma"));
        if (stGru.predictedSeries().isEmpty()
                || mlp.predictedSeries().isEmpty()
                || ewma.predictedSeries().isEmpty()) {
            throw new IllegalStateException("Python /predict/compare-models returned empty predicted_series");
        }
        boolean dlModelReady = root.path("dl_model_ready").asBoolean(false);
        String rawModelUsed = root.path("st_gru_model_used").asText("");
        String stGruModelUsed = !rawModelUsed.isBlank()
                ? rawModelUsed
                : (dlModelReady ? "ST_GRU" : "MLP_NN");
        int elapsedMs = root.path("elapsed_ms").asInt((int) ((System.nanoTime() - startNs) / 1_000_000L));
        return new CompareModelsResult(stGru, stGruModelUsed, mlp, ewma, dlModelReady, false, elapsedMs);
    }

    @SuppressWarnings("unused")
    private PredictResult predictFallback(Long stationId,
                                          String modelName,
                                          int horizonSteps,
                                          List<Map<String, Object>> history,
                                          Throwable ex) {
        if (ex instanceof CallNotPermittedException) {
            log.warn("Python 短时预测熔断器处于开启状态，触发本地 EWMA 降级 (stationId={}, model={})",
                    stationId, modelName);
        } else {
            log.warn("Python 短时预测调用失败 ({}: {})，触发本地 EWMA 降级 (stationId={}, model={})",
                    ex.getClass().getSimpleName(), ex.getMessage(), stationId, modelName);
        }
        return localFallbackPredictor.fallbackEwma(horizonSteps, history);
    }

    @SuppressWarnings("unused")
    private CompareResult predictCompareFallback(Long stationId,
                                                 int horizonSteps,
                                                 List<Map<String, Object>> history,
                                                 List<Double> neighborFlows,
                                                 Throwable ex) {
        if (ex instanceof CallNotPermittedException) {
            log.warn("Python 双模型对比预测熔断器处于开启状态，触发本地对比降级 (stationId={})", stationId);
        } else {
            log.warn("Python 双模型对比预测调用失败 ({}: {})，触发本地对比降级 (stationId={})",
                    ex.getClass().getSimpleName(), ex.getMessage(), stationId);
        }
        return localFallbackPredictor.fallbackCompare(horizonSteps, history, neighborFlows, 0);
    }

    @SuppressWarnings("unused")
    private CompareModelsResult predictCompareModelsFallback(Long stationId,
                                                             int horizonSteps,
                                                             List<Map<String, Object>> history,
                                                             List<Double> neighborFlows,
                                                             Throwable ex) {
        if (ex instanceof CallNotPermittedException) {
            log.warn("Python 三模型对比预测熔断器处于开启状态，触发本地对比降级 (stationId={})", stationId);
        } else {
            log.warn("Python 三模型对比预测调用失败 ({}: {})，触发本地对比降级 (stationId={})",
                    ex.getClass().getSimpleName(), ex.getMessage(), stationId);
        }
        return localFallbackPredictor.fallbackCompareModels(horizonSteps, history, neighborFlows, 0);
    }

    private JsonNode postJson(String path, Map<String, Object> body) {
        String json;
        try {
            json = objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize Python predict request body", ex);
        }

        ResponseEntity<String> resp = restClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .retrieve()
                .toEntity(String.class);

        if (resp.getStatusCode().value() != 200 || resp.getBody() == null || resp.getBody().isBlank()) {
            throw new IllegalStateException("Python predict returned unexpected HTTP " + resp.getStatusCode().value());
        }
        try {
            return objectMapper.readTree(resp.getBody());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to parse Python predict response JSON", ex);
        }
    }

    private List<Map<String, Object>> parseSeries(JsonNode seriesNode) {
        List<Map<String, Object>> series = new ArrayList<>();
        if (seriesNode == null || !seriesNode.isArray()) {
            return series;
        }
        for (JsonNode p : seriesNode) {
            String rawTime = p.path("time").asText("");
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("time", localFallbackPredictor.normalizeHm(rawTime));
            point.put("flow", p.path("flow").asInt());
            series.add(point);
        }
        return series;
    }

    private ModelOutput parseModelOutput(JsonNode node) {
        List<Map<String, Object>> series = parseSeries(node.path("predicted_series"));
        JsonNode m = node.path("metrics");
        return new ModelOutput(
                series,
                localFallbackPredictor.round2(m.path("mae").asDouble()),
                localFallbackPredictor.round2(m.path("rmse").asDouble()),
                localFallbackPredictor.round2(m.path("mape").asDouble())
        );
    }

    private static String normalizeBaseUrl(String serviceUrl) {
        return serviceUrl == null ? "" : serviceUrl.replaceAll("/+$", "");
    }

    private static RestClient buildRestClient(String baseUrl, int timeoutMs) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        Duration timeout = Duration.ofMillis(Math.max(100, timeoutMs));
        requestFactory.setConnectTimeout(timeout);
        requestFactory.setReadTimeout(timeout);

        RestClient.Builder builder = RestClient.builder()
                .requestFactory(requestFactory)
                .requestInterceptor(traceIdInterceptor());
        if (!baseUrl.isBlank()) {
            builder.baseUrl(baseUrl);
        }
        return builder.build();
    }

    static ClientHttpRequestInterceptor traceIdInterceptor() {
        return (request, body, execution) -> {
            String traceId = MDC.get("traceId");
            if (traceId != null && !traceId.isBlank()) {
                request.getHeaders().set("X-Trace-Id", traceId);
            }
            return execution.execute(request, body);
        };
    }

    public record PredictResult(
            String modelUsed,
            List<Map<String, Object>> predictedSeries,
            double mae,
            double rmse,
            double mape,
            boolean fallback
    ) {}

    public record ModelOutput(
            List<Map<String, Object>> predictedSeries,
            double mae,
            double rmse,
            double mape
    ) {}

    public record CompareResult(
            ModelOutput mlpNn,
            ModelOutput ewma,
            boolean fallback,
            int elapsedMs
    ) {}

    public record CompareModelsResult(
            ModelOutput stGru,
            String stGruModelUsed,
            ModelOutput mlpNn,
            ModelOutput ewma,
            boolean dlModelReady,
            boolean fallback,
            int elapsedMs
    ) {}
}
