package com.utfp.traffic.controller;

import com.utfp.traffic.common.ApiResponse;
import com.utfp.traffic.entity.RoadStation;
import com.utfp.traffic.mapper.RoadStationMapper;
import com.utfp.traffic.mapper.TrafficRecordMapper;
import com.utfp.traffic.service.TrafficIngestService;
import com.utfp.traffic.vo.ingest.IngestAcceptedVO;
import com.utfp.traffic.vo.ingest.IngestStatsVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IngestControllerTest {

    @Mock
    private TrafficRecordMapper trafficRecordMapper;
    @Mock
    private RoadStationMapper roadStationMapper;

    private TrafficIngestService trafficIngestService;
    private IngestController controller;

    @BeforeEach
    void setUp() {
        trafficIngestService = new TrafficIngestService(trafficRecordMapper, roadStationMapper, null, null);
        controller = new IngestController(trafficIngestService);
    }

    @AfterEach
    void tearDown() {
        trafficIngestService.shutdown();
    }

    @Test
    void ingestTrafficReturns202WithTypedAcceptedVO() {
        RoadStation station = new RoadStation();
        station.setId(1L);
        station.setStationCode("JN-001");
        station.setFlowThreshold(1200);
        station.setSpeedThreshold(BigDecimal.valueOf(25.0));
        when(roadStationMapper.selectList(null)).thenReturn(List.of(station));
        when(trafficRecordMapper.upsertBatch(anyList())).thenReturn(1);

        TrafficIngestService.IngestRecordItem item = new TrafficIngestService.IngestRecordItem();
        item.setStationCode("JN-001");
        item.setRecordTime("2026-12-22 10:00:00");
        item.setFlowCount(680);
        item.setAvgSpeed(new BigDecimal("38.5"));
        item.setOccupancy(new BigDecimal("28.0"));

        IngestController.IngestBatchRequest req = new IngestController.IngestBatchRequest();
        req.setRecords(List.of(item));
        req.setSyncFlush(true);

        ResponseEntity<ApiResponse<IngestAcceptedVO>> resp = controller.ingestTraffic(req);

        assertEquals(HttpStatus.ACCEPTED, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(202, resp.getBody().getCode());
        assertEquals("accepted", resp.getBody().getMessage());
        IngestAcceptedVO data = resp.getBody().getData();
        assertNotNull(data);
        assertEquals(1, data.accepted());
        assertEquals(1, data.flushed());
        assertTrue(data.syncFlush());
        assertEquals(0, data.queueSize());
        assertEquals(TrafficIngestService.DEFAULT_QUEUE_CAPACITY, data.queueCapacity());
    }

    @Test
    void statsReturnsTypedStatsVO() {
        ApiResponse<IngestStatsVO> resp = controller.stats();

        assertEquals(200, resp.getCode());
        IngestStatsVO data = resp.getData();
        assertNotNull(data);
        assertEquals(0, data.queueSize());
        assertEquals(0, data.queuedCount());
        assertEquals(0, data.inFlightCount());
        assertEquals(TrafficIngestService.DEFAULT_QUEUE_CAPACITY, data.queueCapacity());
        assertEquals(TrafficIngestService.DEFAULT_QUEUE_CAPACITY, data.availablePermits());
        assertEquals(0L, data.acceptedCount());
        assertEquals(0L, data.flushedCount());
        assertEquals(0L, data.persistedCount());
        assertEquals(TrafficIngestService.DEFAULT_FLUSH_BATCH_SIZE, data.flushBatchSize());
        assertEquals(TrafficIngestService.DEFAULT_FLUSH_INTERVAL_MS, data.flushIntervalMs());
    }
}
