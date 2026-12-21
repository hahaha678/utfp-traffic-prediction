package com.utfp.traffic.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DeepSeekClientTest {

    @Test
    void localFallbackIncludesNearbyStationContext() {
        DeepSeekClient client = new DeepSeekClient("", "https://api.deepseek.com/v1", "deepseek-chat", new ObjectMapper());
        assertFalse(client.isConfigured());

        AtomicReference<String> mode = new AtomicReference<>("");
        List<String> chunks = new ArrayList<>();
        String nearby = "经十路千佛山路口（流量 920 辆/h，均速 38.4 km/h，状态：畅通）\n泉城路东口（流量 1140 辆/h，均速 24.0 km/h，状态：缓行）";

        String full = client.streamTrafficAdvice(
                "经十路燕山立交",
                "历下区",
                1480,
                16.5,
                1200,
                "预测晚高峰流量超出警戒阈值。",
                nearby,
                chunks::add,
                mode::set
        );

        assertEquals("local_fallback", mode.get());
        assertFalse(chunks.isEmpty());
        assertEquals(full, String.join("", chunks));
        assertTrue(full.contains("经十路燕山立交"));
        assertTrue(full.contains("历下区"));
        assertTrue(full.contains("经十路千佛山路口"));
        assertTrue(full.contains("泉城路东口"));
        assertTrue(full.contains("畅通"));
    }

    @Test
    void localFallbackStopsImmediatelyWhenCancelled() {
        DeepSeekClient client = new DeepSeekClient("", "https://api.deepseek.com/v1", "deepseek-chat", new ObjectMapper());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<String> chunks = new ArrayList<>();

        client.streamTrafficAdvice(
                "经十路燕山立交",
                "历下区",
                1500,
                15.0,
                1200,
                "拥堵预警",
                "经十路千佛山路口（流量 800 辆/h，均速 40.0 km/h，状态：畅通）",
                chunk -> {
                    chunks.add(chunk);
                    cancelled.set(true);
                },
                ignored -> {},
                cancelled::get
        );

        assertEquals(1, chunks.size(), "Stream must stop emitting chunks once cancelled");
    }

    @Test
    void backwardCompatibleOverloadWorksWithoutNearbyContext() {
        DeepSeekClient client = new DeepSeekClient("", "https://api.deepseek.com/v1", "deepseek-chat", new ObjectMapper());
        AtomicReference<String> mode = new AtomicReference<>("");
        String full = client.streamTrafficAdvice(
                "泉城广场东口",
                "历下区",
                1320,
                21.0,
                1200,
                "实时流量超阈值",
                ignored -> {},
                mode::set
        );
        assertEquals("local_fallback", mode.get());
        assertTrue(full.contains("泉城广场东口"));
        assertTrue(full.contains("暂未检测到同区邻近卡口实时数据"));
    }
}
