package com.utfp.traffic.controller;

import com.utfp.traffic.entity.TrafficRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PredictionControllerPayloadTest {

    @Test
    void buildHistoryPayload_omitsZeroOrNegativeSpeedAndOccupancy_andClampsOccupancy() {
        TrafficRecord missingDefault = new TrafficRecord();
        missingDefault.setRecordTime(LocalDateTime.of(2026, 12, 22, 8, 0, 0));
        missingDefault.setFlowCount(1200);
        missingDefault.setAvgSpeed(BigDecimal.ZERO);
        missingDefault.setOccupancy(BigDecimal.ZERO);

        TrafficRecord negativeAndDirty = new TrafficRecord();
        negativeAndDirty.setRecordTime(LocalDateTime.of(2026, 12, 22, 8, 15, 0));
        negativeAndDirty.setFlowCount(1350);
        negativeAndDirty.setAvgSpeed(new BigDecimal("-5.00"));
        negativeAndDirty.setOccupancy(new BigDecimal("145.50"));

        TrafficRecord normal = new TrafficRecord();
        normal.setRecordTime(LocalDateTime.of(2026, 12, 22, 8, 30, 0));
        normal.setFlowCount(1100);
        normal.setAvgSpeed(new BigDecimal("32.50"));
        normal.setOccupancy(new BigDecimal("48.20"));

        List<Map<String, Object>> payload = PredictionController.buildHistoryPayload(
                List.of(missingDefault, negativeAndDirty, normal)
        );

        assertEquals(3, payload.size());

        Map<String, Object> p0 = payload.get(0);
        assertEquals("2026-12-22 08:00:00", p0.get("time"));
        assertEquals(1200, p0.get("flow"));
        assertFalse(p0.containsKey("speed"));
        assertFalse(p0.containsKey("occupancy"));

        Map<String, Object> p1 = payload.get(1);
        assertFalse(p1.containsKey("speed"));
        assertEquals(100.0, p1.get("occupancy"));

        Map<String, Object> p2 = payload.get(2);
        assertEquals(32.5, p2.get("speed"));
        assertEquals(48.2, p2.get("occupancy"));
    }
}
