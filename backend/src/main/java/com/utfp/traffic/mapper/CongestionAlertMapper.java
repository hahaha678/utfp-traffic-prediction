package com.utfp.traffic.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.utfp.traffic.entity.CongestionAlert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

public interface CongestionAlertMapper extends BaseMapper<CongestionAlert> {

    @Update("""
            UPDATE congestion_alert
            SET status = 1,
                handler_id = #{handlerId},
                handle_note = #{handleNote},
                handled_at = #{handledAt},
                version = version + 1
            WHERE id = #{id}
              AND status = 0
              AND version = #{expectedVersion}
            """)
    int handleAlertOptimistic(@Param("id") Long id,
                              @Param("handlerId") Long handlerId,
                              @Param("handleNote") String handleNote,
                              @Param("handledAt") LocalDateTime handledAt,
                              @Param("expectedVersion") Integer expectedVersion);
}
