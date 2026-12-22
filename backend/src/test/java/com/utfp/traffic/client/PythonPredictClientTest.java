package com.utfp.traffic.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerAspect;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerConfigurationProperties;
import io.github.resilience4j.spring6.fallback.FallbackDecorators;
import io.github.resilience4j.spring6.fallback.FallbackExecutor;
import io.github.resilience4j.spring6.spelresolver.DefaultSpelResolver;
import io.github.resilience4j.spring6.spelresolver.SpelResolver;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.core.StandardReflectionParameterNameDiscoverer;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PythonPredictClientTest {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LocalFallbackPredictor localFallbackPredictor = new LocalFallbackPredictor();

    private List<Map<String, Object>> sampleHistory(int count) {
        List<Map<String, Object>> history = new ArrayList<>();
        LocalDateTime t = LocalDateTime.of(2026, 12, 20, 8, 0, 0);
        for (int i = 0; i < count; i++) {
            int flow = 800 + i * 25 + (i % 3) * 15;
            history.add(Map.of("time", t.plusMinutes(i * 15L).format(FMT), "flow", flow));
        }
        return history;
    }

    @Test
    void localFallbackCompareProducesDistinctSeriesAndValidMetrics() {
        List<Map<String, Object>> history = sampleHistory(20);
        List<Double> neighbors = List.of(1080.0, 1240.0, 1150.0);

        PythonPredictClient.CompareResult result = localFallbackPredictor.fallbackCompare(8, history, neighbors, 0);

        assertNotNull(result);
        assertTrue(result.fallback());
        assertNotNull(result.mlpNn());
        assertNotNull(result.ewma());
        assertEquals(8, result.mlpNn().predictedSeries().size());
        assertEquals(8, result.ewma().predictedSeries().size());

        List<Integer> mlpFlows = new ArrayList<>();
        List<Integer> ewmaFlows = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Map<String, Object> mp = result.mlpNn().predictedSeries().get(i);
            Map<String, Object> ep = result.ewma().predictedSeries().get(i);
            assertTrue(String.valueOf(mp.get("time")).matches("\\d{2}:\\d{2}"));
            assertTrue(String.valueOf(ep.get("time")).matches("\\d{2}:\\d{2}"));
            int mf = ((Number) mp.get("flow")).intValue();
            int ef = ((Number) ep.get("flow")).intValue();
            assertTrue(mf >= 50);
            assertTrue(ef >= 50);
            mlpFlows.add(mf);
            ewmaFlows.add(ef);
        }
        assertNotEquals(mlpFlows, ewmaFlows, "Fallback MLP and EWMA series should be distinct");

        assertTrue(result.mlpNn().mae() >= 0);
        assertTrue(result.mlpNn().rmse() >= result.mlpNn().mae());
        assertTrue(result.mlpNn().mape() >= 0);
        assertTrue(result.ewma().mae() >= 0);
        assertTrue(result.ewma().rmse() >= result.ewma().mae());
        assertTrue(result.ewma().mape() >= 0);
    }

    @Test
    void localFallbackHeuristicMetricsUseRealBacktestInsteadOfFixedEwmaRatio() {
        List<Map<String, Object>> linearHistory = new ArrayList<>();
        LocalDateTime t = LocalDateTime.of(2026, 12, 20, 8, 0, 0);
        for (int i = 0; i < 20; i++) {
            linearHistory.add(Map.of("time", t.plusMinutes(i * 15L).format(FMT), "flow", 800 + i * 25));
        }

        PythonPredictClient.CompareResult result =
                localFallbackPredictor.fallbackCompare(6, linearHistory, List.of(), 0);

        assertTrue(result.fallback());
        assertTrue(result.mlpNn().mae() > result.ewma().mae(),
                "Real backtest should not artificially force fallback heuristic MAE below EWMA MAE");
    }

    @Test
    void localFallbackCompareModelsMirrorsMlpHeuristicAndMarksFallback() {
        List<Map<String, Object>> history = sampleHistory(20);
        List<Double> neighbors = List.of(1080.0, 1240.0, 1150.0);

        PythonPredictClient.CompareModelsResult result =
                localFallbackPredictor.fallbackCompareModels(6, history, neighbors, 0);

        assertNotNull(result);
        assertTrue(result.fallback());
        assertFalse(result.dlModelReady());
        assertEquals("MLP_NN_FALLBACK", result.stGruModelUsed());
        assertEquals(6, result.stGru().predictedSeries().size());
        assertEquals(6, result.mlpNn().predictedSeries().size());
        assertEquals(6, result.ewma().predictedSeries().size());
        assertEquals(result.mlpNn().predictedSeries(), result.stGru().predictedSeries());
        assertEquals(result.mlpNn().mae(), result.stGru().mae());
        assertEquals(result.mlpNn().rmse(), result.stGru().rmse());
        assertEquals(result.mlpNn().mape(), result.stGru().mape());
        assertNotEquals(result.mlpNn().predictedSeries(), result.ewma().predictedSeries(),
                "Fallback heuristic series should remain distinct from EWMA");
    }

    @Test
    void predictSendsExpectedContractPropagatesTraceIdAndParsesResponse() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        AtomicReference<String> capturedTraceId = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/short-term", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            capturedTraceId.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            byte[] out = """
                    {
                      "model_used": "MLP_NN",
                      "predicted_series": [
                        {"time": "2026-12-20 13:15:00", "flow": 1120},
                        {"time": "13:30", "flow": 1185}
                      ],
                      "metrics": {"mae": 30.5, "rmse": 42.0, "mape": 3.8}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        MDC.put("traceId", "trace-short-term-01");
        try {
            int port = server.getAddress().getPort();
            PythonPredictClient client = new PythonPredictClient("http://127.0.0.1:" + port, 2000, objectMapper);
            PythonPredictClient.PredictResult result = client.predict(3L, "MLP_NN", 2, sampleHistory(6));

            assertFalse(result.fallback());
            assertEquals("MLP_NN", result.modelUsed());
            assertEquals(2, result.predictedSeries().size());
            assertEquals("13:15", result.predictedSeries().get(0).get("time"));
            assertEquals(1185, ((Number) result.predictedSeries().get(1).get("flow")).intValue());
            assertEquals(30.5, result.mae());
            assertEquals("trace-short-term-01", capturedTraceId.get());

            JsonNode reqJson = objectMapper.readTree(capturedBody.get());
            assertEquals(3L, reqJson.path("station_id").asLong());
            assertEquals("MLP_NN", reqJson.path("model_name").asText());
            assertEquals(2, reqJson.path("horizon_steps").asInt());
        } finally {
            MDC.remove("traceId");
            server.stop(0);
        }
    }

    @Test
    void predictCompareSendsExpectedContractAndParsesResponse() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/compare", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            String respJson = """
                    {
                      "station_id": 7,
                      "mlp_nn": {
                        "predicted_series": [
                          {"time": "13:15", "flow": 1120},
                          {"time": "13:30", "flow": 1185}
                        ],
                        "metrics": {"mae": 32.4, "rmse": 44.1, "mape": 4.2}
                      },
                      "ewma": {
                        "predicted_series": [
                          {"time": "13:15", "flow": 1090},
                          {"time": "13:30", "flow": 1110}
                        ],
                        "metrics": {"mae": 61.2, "rmse": 79.8, "mape": 8.5}
                      },
                      "elapsed_ms": 18
                    }
                    """;
            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PythonPredictClient client = new PythonPredictClient("http://127.0.0.1:" + port, 2000, objectMapper);
            List<Map<String, Object>> history = sampleHistory(6);
            PythonPredictClient.CompareResult result = client.predictCompare(7L, 2, history, List.of(950.0, 1020.0));

            assertFalse(result.fallback());
            assertEquals(18, result.elapsedMs());
            assertEquals(2, result.mlpNn().predictedSeries().size());
            assertEquals(1185, ((Number) result.mlpNn().predictedSeries().get(1).get("flow")).intValue());
            assertEquals(32.4, result.mlpNn().mae());
            assertEquals(61.2, result.ewma().mae());

            JsonNode reqJson = objectMapper.readTree(capturedBody.get());
            assertEquals(7L, reqJson.path("station_id").asLong());
            assertEquals(2, reqJson.path("horizon_steps").asInt());
            assertEquals(6, reqJson.path("history").size());
            assertEquals(2, reqJson.path("neighbor_flows").size());
            assertEquals(950.0, reqJson.path("neighbor_flows").get(0).asDouble());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void predictCompareModelsParsesThreeModelsWhenStGruReady() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        AtomicReference<String> capturedTraceId = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/compare-models", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            capturedTraceId.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            String respJson = """
                    {
                      "station_id": 9,
                      "st_gru": {
                        "predicted_series": [
                          {"time": "14:00", "flow": 1240},
                          {"time": "14:15", "flow": 1310}
                        ],
                        "metrics": {"mae": 21.5, "rmse": 29.8, "mape": 2.9}
                      },
                      "st_gru_model_used": "ST_GRU",
                      "mlp_nn": {
                        "predicted_series": [
                          {"time": "14:00", "flow": 1190},
                          {"time": "14:15", "flow": 1230}
                        ],
                        "metrics": {"mae": 34.2, "rmse": 45.1, "mape": 4.4}
                      },
                      "ewma": {
                        "predicted_series": [
                          {"time": "14:00", "flow": 1120},
                          {"time": "14:15", "flow": 1140}
                        ],
                        "metrics": {"mae": 59.6, "rmse": 76.4, "mape": 7.9}
                      },
                      "dl_model_ready": true,
                      "elapsed_ms": 27
                    }
                    """;
            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        MDC.put("traceId", "trace-stgru-ready-01");
        try {
            int port = server.getAddress().getPort();
            PythonPredictClient client = new PythonPredictClient("http://127.0.0.1:" + port, 2000, objectMapper);
            List<Map<String, Object>> history = sampleHistory(28);
            PythonPredictClient.CompareModelsResult result =
                    client.predictCompareModels(9L, 2, history, List.of(1080.0, 1140.0));

            assertFalse(result.fallback());
            assertTrue(result.dlModelReady());
            assertEquals("ST_GRU", result.stGruModelUsed());
            assertEquals(27, result.elapsedMs());
            assertEquals(2, result.stGru().predictedSeries().size());
            assertEquals(1310, ((Number) result.stGru().predictedSeries().get(1).get("flow")).intValue());
            assertEquals(21.5, result.stGru().mae());
            assertEquals(34.2, result.mlpNn().mae());
            assertEquals(59.6, result.ewma().mae());
            assertEquals("trace-stgru-ready-01", capturedTraceId.get());

            JsonNode reqJson = objectMapper.readTree(capturedBody.get());
            assertEquals(9L, reqJson.path("station_id").asLong());
            assertEquals(2, reqJson.path("horizon_steps").asInt());
            assertEquals(28, reqJson.path("history").size());
            assertEquals(2, reqJson.path("neighbor_flows").size());
        } finally {
            MDC.remove("traceId");
            server.stop(0);
        }
    }

    @Test
    void predictCompareModelsKeepsFallbackFalseWhenStGruInternallyFallsBack() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/compare-models", exchange -> {
            String respJson = """
                    {
                      "station_id": 10,
                      "st_gru": {
                        "predicted_series": [
                          {"time": "14:00", "flow": 1160},
                          {"time": "14:15", "flow": 1205}
                        ],
                        "metrics": {"mae": 35.0, "rmse": 46.2, "mape": 4.6}
                      },
                      "st_gru_model_used": "MLP_NN",
                      "mlp_nn": {
                        "predicted_series": [
                          {"time": "14:00", "flow": 1160},
                          {"time": "14:15", "flow": 1205}
                        ],
                        "metrics": {"mae": 35.0, "rmse": 46.2, "mape": 4.6}
                      },
                      "ewma": {
                        "predicted_series": [
                          {"time": "14:00", "flow": 1100},
                          {"time": "14:15", "flow": 1120}
                        ],
                        "metrics": {"mae": 62.1, "rmse": 80.5, "mape": 8.4}
                      },
                      "dl_model_ready": false,
                      "elapsed_ms": 14
                    }
                    """;
            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PythonPredictClient client = new PythonPredictClient("http://127.0.0.1:" + port, 2000, objectMapper);
            PythonPredictClient.CompareModelsResult result =
                    client.predictCompareModels(10L, 2, sampleHistory(12), List.of(1020.0));

            assertFalse(result.fallback(), "Online Python internal ST_GRU fallback must keep fallback=false");
            assertFalse(result.dlModelReady());
            assertEquals("MLP_NN", result.stGruModelUsed());
            assertEquals(14, result.elapsedMs());
            assertEquals(2, result.stGru().predictedSeries().size());
            assertEquals(2, result.mlpNn().predictedSeries().size());
            assertEquals(2, result.ewma().predictedSeries().size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rawClientThrowsOnHttp500OrEmptySeriesSoCircuitBreakerCanTrip() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/short-term", exchange -> {
            byte[] out = "{\"predicted_series\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/predict/compare-models", exchange -> {
            byte[] out = "{\"detail\":\"internal error\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PythonPredictClient rawClient = new PythonPredictClient("http://127.0.0.1:" + port, 2000, objectMapper);

            assertThrows(RuntimeException.class,
                    () -> rawClient.predict(1L, "EWMA", 2, sampleHistory(6)),
                    "Empty predicted_series must throw so Resilience4j records a failure");
            assertThrows(RuntimeException.class,
                    () -> rawClient.predictCompareModels(1L, 2, sampleHistory(6), List.of()),
                    "HTTP 500 must throw so Resilience4j records a failure");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void circuitBreakerAopProxyRoutesFailuresToLocalFallbackAndOpensCircuit() throws Exception {
        AtomicInteger httpHits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/compare-models", exchange -> {
            httpHits.incrementAndGet();
            byte[] out = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/predict/short-term", exchange -> {
            httpHits.incrementAndGet();
            byte[] out = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/predict/compare", exchange -> {
            httpHits.incrementAndGet();
            byte[] out = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("predictBaseUrl", String.class, () -> baseUrl);
            ctx.register(CircuitBreakerTestConfig.class);
            ctx.refresh();

            PythonPredictClient proxiedClient = ctx.getBean(PythonPredictClient.class);
            CircuitBreakerRegistry registry = ctx.getBean(CircuitBreakerRegistry.class);
            CircuitBreaker cb = registry.circuitBreaker(PythonPredictClient.CIRCUIT_BREAKER_NAME);

            List<Map<String, Object>> history = sampleHistory(20);
            List<Double> neighbors = List.of(1080.0, 1240.0, 1150.0);

            // Call 1 (compare-models): hits HTTP 500 -> AOP fallback returns local 3-model result
            PythonPredictClient.CompareModelsResult r1 =
                    proxiedClient.predictCompareModels(1L, 6, history, neighbors);
            assertTrue(r1.fallback(), "1st failure should route to LocalFallbackPredictor");
            assertFalse(r1.dlModelReady());
            assertEquals("MLP_NN_FALLBACK", r1.stGruModelUsed());
            assertEquals(6, r1.stGru().predictedSeries().size());
            assertEquals(1, httpHits.get());
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

            // Call 2 (predict): hits HTTP 500 -> reaches minimumNumberOfCalls=2 with 100% failure -> OPEN
            PythonPredictClient.PredictResult r2 = proxiedClient.predict(1L, "MLP_NN", 4, history);
            assertTrue(r2.fallback());
            assertEquals("EWMA_FALLBACK", r2.modelUsed());
            assertEquals(4, r2.predictedSeries().size());
            assertEquals(2, httpHits.get());
            assertEquals(CircuitBreaker.State.OPEN, cb.getState(),
                    "Circuit breaker should open after 2 consecutive failures");

            // Call 3 (predictCompare while OPEN): short-circuited without hitting HTTP server!
            PythonPredictClient.CompareResult r3 = proxiedClient.predictCompare(1L, 6, history, neighbors);
            assertTrue(r3.fallback());
            assertEquals(6, r3.mlpNn().predictedSeries().size());
            assertEquals(6, r3.ewma().predictedSeries().size());
            assertEquals(2, httpHits.get(),
                    "When circuit is OPEN, call must short-circuit directly to fallback without HTTP call");
        } finally {
            server.stop(0);
        }
    }

    @Configuration
    @EnableAspectJAutoProxy
    static class CircuitBreakerTestConfig {

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        LocalFallbackPredictor localFallbackPredictor() {
            return new LocalFallbackPredictor();
        }

        @Bean
        CircuitBreakerRegistry circuitBreakerRegistry() {
            CircuitBreakerConfig cfg = CircuitBreakerConfig.custom()
                    .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                    .slidingWindowSize(4)
                    .minimumNumberOfCalls(2)
                    .failureRateThreshold(50.0f)
                    .waitDurationInOpenState(Duration.ofSeconds(30))
                    .build();
            CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(cfg);
            registry.circuitBreaker(PythonPredictClient.CIRCUIT_BREAKER_NAME, cfg);
            return registry;
        }

        @Bean
        CircuitBreakerAspect circuitBreakerAspect(CircuitBreakerRegistry registry) {
            SpelResolver spelResolver = new DefaultSpelResolver(
                    new SpelExpressionParser(),
                    new StandardReflectionParameterNameDiscoverer(),
                    null);
            FallbackExecutor fallbackExecutor = new FallbackExecutor(
                    spelResolver, new FallbackDecorators(List.of()));
            return new CircuitBreakerAspect(
                    new CircuitBreakerConfigurationProperties(),
                    registry,
                    List.of(),
                    fallbackExecutor,
                    spelResolver);
        }

        @Bean
        PythonPredictClient pythonPredictClient(String predictBaseUrl,
                                                ObjectMapper objectMapper,
                                                LocalFallbackPredictor localFallbackPredictor) {
            return new PythonPredictClient(predictBaseUrl, 1500, objectMapper, localFallbackPredictor);
        }
    }
}
