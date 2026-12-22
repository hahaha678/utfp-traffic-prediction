package com.utfp.traffic.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.utfp.traffic.entity.TrafficRecord;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface TrafficRecordMapper extends BaseMapper<TrafficRecord> {
    @Select("SELECT COALESCE(SUM(flow_count), 0) FROM traffic_record WHERE station_id = #{stationId} AND record_time > #{sinceTime}")
    Long sumFlowSince(@Param("stationId") Long stationId, @Param("sinceTime") LocalDateTime sinceTime);

    @Select("""
            SELECT tr.*
            FROM traffic_record tr
            INNER JOIN (
                SELECT tr2.station_id, MAX(tr2.record_time) AS max_time
                FROM traffic_record tr2
                INNER JOIN road_station rs ON rs.id = tr2.station_id
                WHERE rs.status = 1
                GROUP BY tr2.station_id
            ) latest ON tr.station_id = latest.station_id AND tr.record_time = latest.max_time
            """)
    List<TrafficRecord> selectLatestForEnabledStations();

    @Select("""
            SELECT tr.station_id AS stationId, COALESCE(SUM(tr.flow_count), 0) AS sumFlow
            FROM traffic_record tr
            INNER JOIN (
                SELECT tr2.station_id, MAX(tr2.record_time) AS max_time
                FROM traffic_record tr2
                INNER JOIN road_station rs ON rs.id = tr2.station_id
                WHERE rs.status = 1
                GROUP BY tr2.station_id
            ) latest ON tr.station_id = latest.station_id
            WHERE tr.record_time > DATE_SUB(latest.max_time, INTERVAL 24 HOUR)
            GROUP BY tr.station_id
            """)
    List<Map<String, Object>> select24hFlowSumForEnabledStations();

    default int upsertBatch(List<TrafficRecord> records) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        return upsertBatchInternal(records);
    }

    @Insert("""
            <script>
            INSERT INTO traffic_record (station_id, record_time, flow_count, avg_speed, occupancy, congestion_level)
            VALUES
            <foreach collection="records" item="item" separator=",">
                (#{item.stationId}, #{item.recordTime}, #{item.flowCount}, #{item.avgSpeed}, #{item.occupancy}, #{item.congestionLevel})
            </foreach>
            ON DUPLICATE KEY UPDATE
                flow_count = VALUES(flow_count),
                avg_speed = VALUES(avg_speed),
                occupancy = VALUES(occupancy),
                congestion_level = VALUES(congestion_level)
            </script>
            """)
    int upsertBatchInternal(@Param("records") List<TrafficRecord> records);

    default int insertIgnoreBatch(List<TrafficRecord> records) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        return insertIgnoreBatchInternal(records);
    }

    @Insert("""
            <script>
            INSERT IGNORE INTO traffic_record (station_id, record_time, flow_count, avg_speed, occupancy, congestion_level)
            VALUES
            <foreach collection="records" item="item" separator=",">
                (#{item.stationId}, #{item.recordTime}, #{item.flowCount}, #{item.avgSpeed}, #{item.occupancy}, #{item.congestionLevel})
            </foreach>
            </script>
            """)
    int insertIgnoreBatchInternal(@Param("records") List<TrafficRecord> records);
}
