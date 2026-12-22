package com.utfp.traffic.infra;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.utfp.traffic.client.PythonPredictClient;
import com.utfp.traffic.common.ApiResponse;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TraceIdFilterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void adoptsValidTraceIdSetsHeaderBeforeDoFilterAndCleansMdc() throws Exception {
        SlowRequestTracker tracker = new SlowRequestTracker();
        TraceIdFilter filter = new TraceIdFilter(tracker, 500L);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/dashboard/summary");
        req.addHeader(TraceIdFilter.TRACE_ID_HEADER, "req_trace-2026_OK");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        AtomicReference<String> mdcInsideChain = new AtomicReference<>();
        AtomicReference<String> headerInsideChain = new AtomicReference<>();
        AtomicReference<String> apiRespTraceId = new AtomicReference<>();

        FilterChain chain = (r, res) -> {
            mdcInsideChain.set(MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY));
            headerInsideChain.set(((MockHttpServletResponse) res).getHeader(TraceIdFilter.TRACE_ID_HEADER));
            apiRespTraceId.set(ApiResponse.ok("ok").getTraceId());
        };

        filter.doFilter(req, resp, chain);

        assertEquals("req_trace-2026_OK", mdcInsideChain.get());
        assertEquals("req_trace-2026_OK", headerInsideChain.get(), "S6: X-Trace-Id must be set BEFORE chain.doFilter");
        assertEquals("req_trace-2026_OK", apiRespTraceId.get());
        assertEquals("req_trace-2026_OK", resp.getHeader(TraceIdFilter.TRACE_ID_HEADER));
        assertNull(MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY), "MDC must be cleared in finally");
    }

    @Test
    void rejectsInvalidOrCrlfTraceIdAndGenerates16CharLowerHex() throws Exception {
        SlowRequestTracker tracker = new SlowRequestTracker();
        TraceIdFilter filter = new TraceIdFilter(tracker, 500L);

        String[] invalidInputs = {
                null,
                "",
                "   ",
                "abc\r\nX-Injected: evil",
                "abc123\n",
                "bad trace id!",
                "a".repeat(65)
        };

        for (String bad : invalidInputs) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/health");
            if (bad != null) {
                req.addHeader(TraceIdFilter.TRACE_ID_HEADER, bad);
            }
            MockHttpServletResponse resp = new MockHttpServletResponse();

            filter.doFilter(req, resp, (r, res) -> {});

            String assigned = resp.getHeader(TraceIdFilter.TRACE_ID_HEADER);
            assertNotNull(assigned);
            assertTrue(assigned.matches("^[0-9a-f]{16}$"),
                    "Expected 16-char lowercase hex for input=" + bad + ", got=" + assigned);
            assertNull(MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY));
        }
    }

    @Test
    void clearsMdcEvenWhenDownstreamThrows() {
        SlowRequestTracker tracker = new SlowRequestTracker();
        TraceIdFilter filter = new TraceIdFilter(tracker, 500L);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/fail");
        req.addHeader(TraceIdFilter.TRACE_ID_HEADER, "trace-err-01");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        assertThrows(RuntimeException.class, () ->
                filter.doFilter(req, resp, (r, res) -> {
                    assertEquals("trace-err-01", MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY));
                    throw new RuntimeException("boom");
                }));

        assertNull(MDC.get(TraceIdFilter.MDC_TRACE_ID_KEY));
    }

    @Test
    void recordsSlowRequestWithoutQueryStringAndExcludesSseWsActuator() throws Exception {
        SlowRequestTracker tracker = new SlowRequestTracker();
        AtomicInteger clockTick = new AtomicInteger(0);
        // Each doFilter call calls nanoTime twice: start=0, end=650ms
        TraceIdFilter filter = new TraceIdFilter(tracker, 500L, () -> {
            int tick = clockTick.getAndIncrement();
            return (tick % 2 == 0) ? 1_000_000_000L : 1_650_000_000L;
        });

        // 1. Slow normal API with sensitive query string -> recorded WITHOUT query string (S11)
        MockHttpServletRequest slowReq = new MockHttpServletRequest("GET", "/api/v1/traffic/records");
        slowReq.setQueryString("token=secret123&stationId=1");
        slowReq.addHeader(TraceIdFilter.TRACE_ID_HEADER, "slow-trace-1");
        MockHttpServletResponse slowResp = new MockHttpServletResponse();
        filter.doFilter(slowReq, slowResp, (r, res) -> ((MockHttpServletResponse) res).setStatus(200));

        assertEquals(1L, tracker.getSlowRequestTotalCount());
        List<SlowRequestTracker.SlowRequestRecord> recent = tracker.getRecentSlowRequests();
        assertEquals(1, recent.size());
        assertEquals("slow-trace-1", recent.get(0).traceId());
        assertEquals("GET", recent.get(0).method());
        assertEquals("/api/v1/traffic/records", recent.get(0).uri());
        assertFalse(recent.get(0).uri().contains("secret123"));
        assertEquals(200, recent.get(0).status());
        assertEquals(650L, recent.get(0).elapsedMs());
        assertNotNull(recent.get(0).timestamp());

        // 2. Excluded URIs should NOT be recorded even when elapsed >= 500ms
        String[] excludedUris = {
                "/api/v1/alerts/1/ai-advice",
                "/api/v1/alerts/1/ai-chat",
                "/ws",
                "/ws/websocket",
                "/actuator/health",
                "/actuator/prometheus"
        };
        for (String uri : excludedUris) {
            MockHttpServletRequest exReq = new MockHttpServletRequest("POST", uri);
            MockHttpServletResponse exResp = new MockHttpServletResponse();
            filter.doFilter(exReq, exResp, (r, res) -> {});
        }
        assertEquals(1L, tracker.getSlowRequestTotalCount(), "Excluded URIs must not increment slow count");
    }

    @Test
    void slowRequestTrackerCapsRecentListAt20WhileCountingAll() {
        SlowRequestTracker tracker = new SlowRequestTracker();
        for (int i = 1; i <= 25; i++) {
            tracker.record("trace-" + i, "GET", "/api/v1/stations/" + i + "?secret=1", 200, 500L + i);
        }
        assertEquals(25L, tracker.getSlowRequestTotalCount());
        List<SlowRequestTracker.SlowRequestRecord> recent = tracker.getRecentSlowRequests();
        assertEquals(20, recent.size());
        assertEquals("trace-25", recent.get(0).traceId());
        assertEquals("/api/v1/stations/25", recent.get(0).uri());
        assertEquals("trace-6", recent.get(19).traceId());
    }

    @Test
    void apiResponseOmitsTraceIdWhenMdcIsEmptyAndIncludesWhenPresent() throws Exception {
        MDC.clear();
        String jsonWithout = objectMapper.writeValueAsString(ApiResponse.ok("hello"));
        assertFalse(jsonWithout.contains("traceId"), "traceId should be omitted when null");

        MDC.put("traceId", "resp-trace-99");
        String jsonWith = objectMapper.writeValueAsString(ApiResponse.ok("hello"));
        assertTrue(jsonWith.contains("\"traceId\":\"resp-trace-99\""));
    }

    @Test
    void registeredViaFilterRegistrationBeanOnlyWithoutDoubleComponentRegistration() {
        assertNull(TraceIdFilter.class.getAnnotation(Component.class),
                "TraceIdFilter must not be annotated with @Component to prevent double registration");

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(SlowRequestTracker.class, TraceIdFilter.RegistrationConfig.class);
            ctx.refresh();

            assertEquals(0, ctx.getBeansOfType(TraceIdFilter.class).size(),
                    "TraceIdFilter should only be registered through FilterRegistrationBean");
            @SuppressWarnings("unchecked")
            FilterRegistrationBean<TraceIdFilter> reg = ctx.getBean(FilterRegistrationBean.class);
            assertNotNull(reg.getFilter());
            assertEquals(Ordered.HIGHEST_PRECEDENCE, reg.getOrder());
        }
    }

    @Test
    void pythonPredictClientPropagatesTraceIdHeaderFromMdc() throws Exception {
        AtomicReference<String> capturedPredictTrace = new AtomicReference<>();
        AtomicReference<String> capturedCompareTrace = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/predict/short-term", exchange -> {
            capturedPredictTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            byte[] out = """
                    {
                      "model_used": "EWMA",
                      "predicted_series": [{"time": "10:15", "flow": 900}],
                      "metrics": {"mae": 10.0, "rmse": 12.0, "mape": 2.0}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/predict/compare", exchange -> {
            capturedCompareTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            byte[] out = """
                    {
                      "mlp_nn": {"predicted_series": [{"time": "10:15", "flow": 920}], "metrics": {"mae": 10.0, "rmse": 12.0, "mape": 2.0}},
                      "ewma": {"predicted_series": [{"time": "10:15", "flow": 900}], "metrics": {"mae": 15.0, "rmse": 18.0, "mape": 3.0}},
                      "elapsed_ms": 5
                    }
                    """.getBytes(StandardCharsets.UTF_8);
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
            List<Map<String, Object>> history = List.of(Map.of("time", "2026-12-20 10:00:00", "flow", 880));

            MDC.put("traceId", "py-trace-001");
            PythonPredictClient.PredictResult p = client.predict(1L, "EWMA", 1, history);
            assertFalse(p.fallback());
            assertEquals("py-trace-001", capturedPredictTrace.get());

            MDC.put("traceId", "py-trace-002");
            PythonPredictClient.CompareResult c = client.predictCompare(1L, 1, history, List.of(850.0));
            assertFalse(c.fallback());
            assertEquals("py-trace-002", capturedCompareTrace.get());
        } finally {
            server.stop(0);
        }
    }
}
