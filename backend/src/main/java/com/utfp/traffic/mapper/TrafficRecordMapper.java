package com.utfp.traffic.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.utfp.traffic.entity.TrafficRecord;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;

public interface TrafficRecordMapper extends BaseMapper<TrafficRecord> {
    @Select("SELECT COALESCE(SUM(flow_count), 0) FROM traffic_record WHERE station_id = #{stationId} AND record_time > #{sinceTime}")
    Long sumFlowSince(@Param("stationId") Long stationId, @Param("sinceTime") LocalDateTime sinceTime);
}
