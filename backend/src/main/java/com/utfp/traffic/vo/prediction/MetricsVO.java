package com.utfp.traffic.vo.prediction;

import com.utfp.traffic.client.PythonPredictClient;

/**
 * 预测回测误差指标视图对象（JSON 契约：{@code mae}, {@code rmse}, {@code mape}）。
 */
public record MetricsVO(
        double mae,
        double rmse,
        double mape
) {
    public static MetricsVO from(double mae, double rmse, double mape) {
        return new MetricsVO(mae, rmse, mape);
    }

    public static MetricsVO from(PythonPredictClient.ModelOutput output) {
        if (output == null) {
            return new MetricsVO(0.0, 0.0, 0.0);
        }
        return new MetricsVO(output.mae(), output.rmse(), output.mape());
    }
}
