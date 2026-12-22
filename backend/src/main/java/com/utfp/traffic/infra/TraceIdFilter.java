package com.utfp.traffic.infra;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 全链路 TraceId 入口过滤器与慢请求采样器。
 * 通过内部 RegistrationConfig 注册为 Ordered.HIGHEST_PRECEDENCE 的 FilterRegistrationBean，
 * 类本身不标注 @Component，避免 Spring Boot 重复注册两份过滤器实例。
 */
public class TraceIdFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(TraceIdFilter.class);

    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String MDC_TRACE_ID_KEY = "traceId";
    private static final Pattern VALID_TRACE_ID = Pattern.compile("\\A[A-Za-z0-9_-]{1,64}\\z");
    private static final HexFormat HEX_FORMAT = HexFormat.of();

    private final SlowRequestTracker slowRequestTracker;
    private final long slowThresholdMs;
    private final LongSupplier nanoTimeSupplier;

    public TraceIdFilter(SlowRequestTracker slowRequestTracker, long slowThresholdMs) {
        this(slowRequestTracker, slowThresholdMs, System::nanoTime);
    }

    TraceIdFilter(SlowRequestTracker slowRequestTracker, long slowThresholdMs, LongSupplier nanoTimeSupplier) {
        this.slowRequestTracker = slowRequestTracker;
        this.slowThresholdMs = Math.max(1L, slowThresholdMs);
        this.nanoTimeSupplier = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String traceId = resolveOrGenerateTraceId(request.getHeader(TRACE_ID_HEADER));
        long startNs = nanoTimeSupplier.getAsLong();

        // S6: 必须在 chain.doFilter 之前写入 X-Trace-Id 响应头与 MDC，确保 SSE 与流式 CSV 导出不丢响应头
        MDC.put(MDC_TRACE_ID_KEY, traceId);
        response.setHeader(TRACE_ID_HEADER, traceId);

        try {
            chain.doFilter(request, response);
        } finally {
            try {
                long elapsedMs = Math.max(0L, (nanoTimeSupplier.getAsLong() - startNs) / 1_000_000L);
                String uri = request.getRequestURI();
                log.debug("request method={} uri={} status={} elapsedMs={}ms",
                        request.getMethod(), uri, response.getStatus(), elapsedMs);
                if (elapsedMs >= slowThresholdMs && !isExcludedFromSlowTracking(uri)) {
                    int status = response.getStatus();
                    log.warn("Slow request detected: method={} uri={} status={} elapsedMs={}ms thresholdMs={}ms",
                            request.getMethod(), uri, status, elapsedMs, slowThresholdMs);
                    if (slowRequestTracker != null) {
                        slowRequestTracker.record(traceId, request.getMethod(), uri, status, elapsedMs);
                    }
                }
            } finally {
                MDC.remove(MDC_TRACE_ID_KEY);
            }
        }
    }

    static String resolveOrGenerateTraceId(String incoming) {
        if (incoming != null && VALID_TRACE_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return HEX_FORMAT.toHexDigits(ThreadLocalRandom.current().nextLong());
    }

    static boolean isExcludedFromSlowTracking(String uri) {
        if (uri == null || uri.isEmpty()) {
            return false;
        }
        return uri.contains("/ai-advice")
                || uri.contains("/ai-chat")
                || uri.equals("/ws")
                || uri.startsWith("/ws/")
                || uri.equals("/actuator")
                || uri.startsWith("/actuator/");
    }

    @Configuration(proxyBeanMethods = false)
    public static class RegistrationConfig {

        @Bean
        public FilterRegistrationBean<TraceIdFilter> traceIdFilterRegistration(
                SlowRequestTracker slowRequestTracker,
                @Value("${utfp.observability.slow-request-ms:500}") long slowThresholdMs) {
            FilterRegistrationBean<TraceIdFilter> registration = new FilterRegistrationBean<>();
            registration.setFilter(new TraceIdFilter(slowRequestTracker, slowThresholdMs));
            registration.addUrlPatterns("/*");
            registration.setName("traceIdFilter");
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }
    }
}
