package com.utfp.traffic.vo.prediction;

import com.utfp.traffic.entity.TrafficRecord;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 预测/历史曲线单点视图对象（JSON 契约：{@code time}, {@code flow}）。
 */
public record PredictPointVO(
        String time,
        int flow
) {
    public static PredictPointVO from(Map<String, Object> raw) {
        if (raw == null) {
            return new PredictPointVO("", 0);
        }
        String time = raw.get("time") == null ? "" : String.valueOf(raw.get("time"));
        Object rawFlow = raw.get("flow");
        int flow = 0;
        if (rawFlow instanceof Number num) {
            flow = num.intValue();
        } else if (rawFlow != null) {
            try {
                flow = Integer.parseInt(String.valueOf(rawFlow));
            } catch (NumberFormatException ignored) {
                flow = 0;
            }
        }
        return new PredictPointVO(time, flow);
    }

    public static PredictPointVO fromRecord(TrafficRecord record, DateTimeFormatter formatter) {
        String time = record.getRecordTime() == null ? "" : record.getRecordTime().format(formatter);
        int flow = record.getFlowCount() == null ? 0 : record.getFlowCount();
        return new PredictPointVO(time, flow);
    }

    public static List<PredictPointVO> fromList(List<Map<String, Object>> rawList) {
        if (rawList == null || rawList.isEmpty()) {
            return Collections.emptyList();
        }
        List<PredictPointVO> result = new ArrayList<>(rawList.size());
        for (Map<String, Object> item : rawList) {
            result.add(from(item));
        }
        return Collections.unmodifiableList(result);
    }
}
