package com.utfp.traffic.vo;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PageResultTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void convertsFromMyBatisPlusPageAndSerializesCompatibleJsonContract() throws Exception {
        Page<Integer> mpPage = new Page<>(2, 10);
        mpPage.setTotal(25);
        mpPage.setRecords(List.of(101, 102));

        PageResult<String> result = PageResult.from(mpPage, id -> "item-" + id);

        assertEquals(List.of("item-101", "item-102"), result.records());
        assertEquals(25L, result.total());
        assertEquals(2, result.page());
        assertEquals(10, result.size());

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(result));
        assertTrue(json.has("records"));
        assertTrue(json.has("total"));
        assertTrue(json.has("page"));
        assertTrue(json.has("size"));
        assertEquals(4, json.size());
        assertEquals("item-101", json.get("records").get(0).asText());
        assertEquals(25L, json.get("total").asLong());
        assertEquals(2, json.get("page").asInt());
        assertEquals(10, json.get("size").asInt());
    }

    @Test
    void handlesNullPageGracefully() {
        PageResult<String> direct = PageResult.from(null);
        assertTrue(direct.records().isEmpty());
        assertEquals(0L, direct.total());
        assertEquals(1, direct.page());
        assertEquals(10, direct.size());

        PageResult<String> mapped = PageResult.<Integer, String>from(null, String::valueOf);
        assertTrue(mapped.records().isEmpty());
        assertEquals(0L, mapped.total());
    }
}
