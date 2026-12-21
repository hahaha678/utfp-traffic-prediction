package com.utfp.traffic.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@TableName("road_station")
public class RoadStation {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String stationCode;
    private String stationName;
    private String district;
    private BigDecimal longitude;
    private BigDecimal latitude;
    private Integer flowThreshold;
    private BigDecimal speedThreshold;
    private Integer status;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getStationCode() { return stationCode; }
    public void setStationCode(String stationCode) { this.stationCode = stationCode; }
    public String getStationName() { return stationName; }
    public void setStationName(String stationName) { this.stationName = stationName; }
    public String getDistrict() { return district; }
    public void setDistrict(String district) { this.district = district; }
    public BigDecimal getLongitude() { return longitude; }
    public void setLongitude(BigDecimal longitude) { this.longitude = longitude; }
    public BigDecimal getLatitude() { return latitude; }
    public void setLatitude(BigDecimal latitude) { this.latitude = latitude; }
    public Integer getFlowThreshold() { return flowThreshold; }
    public void setFlowThreshold(Integer flowThreshold) { this.flowThreshold = flowThreshold; }
    public BigDecimal getSpeedThreshold() { return speedThreshold; }
    public void setSpeedThreshold(BigDecimal speedThreshold) { this.speedThreshold = speedThreshold; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
