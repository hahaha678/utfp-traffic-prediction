package com.utfp.traffic.vo.station;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * CSV 批量导入汇总结果 VO。
 */
public record CsvImportResultVO(
        int imported,
        int skipped,
        int alertsCreated,
        int alertsSkippedDuplicate,
        List<CsvFailedRowVO> failedRows
) {
    public CsvImportResultVO {
        failedRows = failedRows == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(failedRows));
    }

    public static CsvImportResultVO of(int imported,
                                       int skipped,
                                       int alertsCreated,
                                       int alertsSkippedDuplicate,
                                       List<CsvFailedRowVO> failedRows) {
        return new CsvImportResultVO(imported, skipped, alertsCreated, alertsSkippedDuplicate, failedRows);
    }
}
