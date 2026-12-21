package com.utfp.traffic.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@TableName("traffic_record")
public class TrafficRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long stationId;
    private LocalDateTime recordTime;
    private Integer flowCount;
    private BigDecimal avgSpeed;
    private BigDecimal occupancy;
    private Integer congestionLevel;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getStationId() { return stationId; }
    public void setStationId(Long stationId) { this.stationId = stationId; }
    public LocalDateTime getRecordTime() { return recordTime; }
    public void setRecordTime(LocalDateTime recordTime) { this.recordTime = recordTime; }
    public Integer getFlowCount() { return flowCount; }
    public void setFlowCount(Integer flowCount) { this.flowCount = flowCount; }
    public BigDecimal getAvgSpeed() { return avgSpeed; }
    public void setAvgSpeed(BigDecimal avgSpeed) { this.avgSpeed = avgSpeed; }
    public BigDecimal getOccupancy() { return occupancy; }
    public void setOccupancy(BigDecimal occupancy) { this.occupancy = occupancy; }
    public Integer getCongestionLevel() { return congestionLevel; }
    public void setCongestionLevel(Integer congestionLevel) { this.congestionLevel = congestionLevel; }
}
