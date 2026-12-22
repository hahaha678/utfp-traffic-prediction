package com.utfp.traffic.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PythonPredictClientTest {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final ObjectMapper objectMapper = new ObjectMapper();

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
    void predictCompareFallsBackWhenPythonServiceUnreachable() {
        PythonPredictClient client = new PythonPredictClient("http://127.0.0.1:19999", 500, objectMapper);
        List<Map<String, Object>> history = sampleHistory(20);
        List<Double> neighbors = List.of(1080.0, 1240.0, 1150.0);

        PythonPredictClient.CompareResult result = client.predictCompare(1L, 8, history, neighbors);

        assertNotNull(result);
        assertTrue(result.fallback(), "Should fall back when Python microservice is unreachable");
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
    void fallbackHeuristicMetricsUseRealBacktestInsteadOfFixedEwmaRatio() {
        PythonPredictClient client = new PythonPredictClient("http://127.0.0.1:19999", 500, objectMapper);
        // 构造纯线性增长序列：EWMA 趋势模型在无周期噪声下几乎零误差，而带周期项的启发式降级曲线会产生真实回测误差
        List<Map<String, Object>> linearHistory = new ArrayList<>();
        LocalDateTime t = LocalDateTime.of(2026, 12, 20, 8, 0, 0);
        for (int i = 0; i < 20; i++) {
            linearHistory.add(Map.of("time", t.plusMinutes(i * 15L).format(FMT), "flow", 800 + i * 25));
        }

        PythonPredictClient.CompareResult result = client.predictCompare(1L, 6, linearHistory, List.of());

        assertTrue(result.fallback());
        assertTrue(result.mlpNn().mae() > result.ewma().mae(),
                "Real backtest should not artificially force fallback heuristic MAE below EWMA MAE");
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
}
