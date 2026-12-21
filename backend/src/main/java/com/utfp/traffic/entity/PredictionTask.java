package com.utfp.traffic.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@TableName("prediction_task")
public class PredictionTask {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long stationId;
    private Long userId;
    private String modelName;
    private Integer horizonSteps;
    private String predictedSeries;
    private BigDecimal mae;
    private BigDecimal rmse;
    private BigDecimal mape;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getStationId() { return stationId; }
    public void setStationId(Long stationId) { this.stationId = stationId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public Integer getHorizonSteps() { return horizonSteps; }
    public void setHorizonSteps(Integer horizonSteps) { this.horizonSteps = horizonSteps; }
    public String getPredictedSeries() { return predictedSeries; }
    public void setPredictedSeries(String predictedSeries) { this.predictedSeries = predictedSeries; }
    public BigDecimal getMae() { return mae; }
    public void setMae(BigDecimal mae) { this.mae = mae; }
    public BigDecimal getRmse() { return rmse; }
    public void setRmse(BigDecimal rmse) { this.rmse = rmse; }
    public BigDecimal getMape() { return mape; }
    public void setMape(BigDecimal mape) { this.mape = mape; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
