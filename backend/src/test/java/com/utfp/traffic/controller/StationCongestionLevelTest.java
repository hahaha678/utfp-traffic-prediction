package com.utfp.traffic.controller;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StationCongestionLevelTest {

    @Test
    void highFlowTriggersCongestion() {
        int level = StationController.evaluateCongestionLevel(
                1250, BigDecimal.valueOf(35.0), 1200, BigDecimal.valueOf(25.0));
        assertEquals(2, level);
    }

    @Test
    void lowSpeedTriggersCongestionEvenWhenFlowIsModerate() {
        int level = StationController.evaluateCongestionLevel(
                800, BigDecimal.valueOf(24.5), 1200, BigDecimal.valueOf(25.0));
        assertEquals(2, level);
    }

    @Test
    void borderlineFlowOrSpeedTriggersSlow() {
        int byFlow = StationController.evaluateCongestionLevel(
                980, BigDecimal.valueOf(45.0), 1200, BigDecimal.valueOf(25.0));
        assertEquals(1, byFlow);

        int bySpeed = StationController.evaluateCongestionLevel(
                600, BigDecimal.valueOf(30.0), 1200, BigDecimal.valueOf(25.0));
        assertEquals(1, bySpeed);
    }

    @Test
    void normalFlowAndHighSpeedReturnsSmooth() {
        int level = StationController.evaluateCongestionLevel(
                600, BigDecimal.valueOf(45.0), 1200, BigDecimal.valueOf(25.0));
        assertEquals(0, level);
    }
}
