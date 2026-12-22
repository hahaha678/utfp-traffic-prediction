package com.utfp.traffic.vo.station;

/**
 * CSV 导入单行失败明细 VO。
 */
public record CsvFailedRowVO(
        int line,
        String reason,
        String raw
) {
    public static CsvFailedRowVO of(int line, String reason, String raw) {
        return new CsvFailedRowVO(line, reason, raw);
    }
}
