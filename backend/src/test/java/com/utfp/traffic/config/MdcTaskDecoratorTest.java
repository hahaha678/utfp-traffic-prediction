package com.utfp.traffic.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MdcTaskDecoratorTest {

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void propagatesMdcToWorkerThreadAndCleansUpAfterExecution() throws Exception {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("mdc-test-");
        executor.setTaskDecorator(new MdcTaskDecorator());
        executor.initialize();

        try {
            MDC.put("traceId", "async-trace-001");
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> MDC.get("traceId"), executor);
            assertEquals("async-trace-001", first.get(5, TimeUnit.SECONDS));

            // Clear caller MDC and submit a second task on the same single worker thread -> must NOT leak prior traceId
            MDC.clear();
            CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> MDC.get("traceId"), executor);
            assertNull(second.get(5, TimeUnit.SECONDS), "Worker thread MDC must be cleared between tasks");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void restoresPreviousContextEvenWhenTaskThrows() {
        MdcTaskDecorator decorator = new MdcTaskDecorator();

        MDC.put("traceId", "caller-trace");
        Runnable decorated = decorator.decorate(() -> {
            assertEquals("caller-trace", MDC.get("traceId"));
            throw new IllegalStateException("task failed");
        });

        // Simulate worker thread having a pre-existing MDC context (e.g. CallerRunsPolicy)
        MDC.put("traceId", "pre-existing-trace");
        assertThrows(IllegalStateException.class, decorated::run);
        assertEquals("pre-existing-trace", MDC.get("traceId"), "Previous MDC context must be restored on exception");
    }

    @Test
    void allFourThreadPoolConfigExecutorsPropagateMdc() throws Exception {
        ThreadPoolConfig config = new ThreadPoolConfig();
        List<ThreadPoolTaskExecutor> pools = List.of(
                config.aiSseExecutor(),
                config.ingestConsumerExecutor(),
                config.asyncAuditExecutor(),
                config.alertEventExecutor()
        );

        try {
            for (int i = 0; i < pools.size(); i++) {
                ThreadPoolTaskExecutor pool = pools.get(i);
                String expectedTrace = "pool-trace-" + i;
                MDC.put("traceId", expectedTrace);
                AtomicReference<String> seen = new AtomicReference<>();
                CompletableFuture<Void> cf = CompletableFuture.runAsync(
                        () -> seen.set(MDC.get("traceId")), pool);
                cf.get(5, TimeUnit.SECONDS);
                assertEquals(expectedTrace, seen.get(), "Pool #" + i + " must propagate traceId");
            }
        } finally {
            for (ThreadPoolTaskExecutor pool : pools) {
                pool.shutdown();
            }
        }
    }
}
