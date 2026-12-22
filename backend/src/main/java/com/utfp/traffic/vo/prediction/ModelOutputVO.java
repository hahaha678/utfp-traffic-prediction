package com.utfp.traffic.vo.prediction;

import com.utfp.traffic.client.PythonPredictClient;

import java.util.Collections;
import java.util.List;

/**
 * 单个预测模型的输出视图对象（JSON 契约：{@code predictedSeries}, {@code metrics}）。
 */
public record ModelOutputVO(
        List<PredictPointVO> predictedSeries,
        MetricsVO metrics
) {
    public ModelOutputVO {
        predictedSeries = predictedSeries == null ? Collections.emptyList() : List.copyOf(predictedSeries);
        metrics = metrics == null ? new MetricsVO(0.0, 0.0, 0.0) : metrics;
    }

    public static ModelOutputVO from(PythonPredictClient.ModelOutput output) {
        if (output == null) {
            return new ModelOutputVO(Collections.emptyList(), new MetricsVO(0.0, 0.0, 0.0));
        }
        return new ModelOutputVO(
                PredictPointVO.fromList(output.predictedSeries()),
                MetricsVO.from(output)
        );
    }
}
