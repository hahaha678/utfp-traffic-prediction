from typing import List, Tuple, Dict, Optional
import numpy as np
from utils.metrics import compute_metrics


def predict_ewma(flows: List[float], horizon_steps: int = 6, alpha: float = 0.45, beta: float = 0.15, eval_steps: Optional[int] = None) -> Tuple[List[int], Dict[str, float]]:
    """
    经典双指数平滑（Holt 线性趋势 EWMA）基线模型：
    - 返回未来 horizon_steps 步预测值
    - 在末尾窗口执行一步滚动回测计算真实 MAE/RMSE/MAPE
    """
    arr = np.asarray(flows, dtype=float)
    if len(arr) == 0:
        return [500] * horizon_steps, {"mae": 0.0, "rmse": 0.0, "mape": 0.0}

    finite_vals = arr[np.isfinite(arr)]
    fallback_fill = float(np.mean(finite_vals)) if len(finite_vals) > 0 else 500.0
    arr = np.maximum(0.0, np.where(np.isfinite(arr), arr, fallback_fill))

    if len(arr) == 1:
        last_val = int(round(arr[-1]))
        return [last_val] * horizon_steps, {"mae": 0.0, "rmse": 0.0, "mape": 0.0}

    min_floor = 0.0 if float(np.max(arr)) < 50.0 else 50.0
    level = float(arr[0])
    trend = float(arr[1] - arr[0])
    y_true, y_pred = [], []
    if eval_steps is not None and eval_steps > 0:
        backtest_start = max(1, len(arr) - int(eval_steps))
    else:
        backtest_start = 1 if len(arr) < 6 else max(4, len(arr) - 16)

    for i in range(1, len(arr)):
        one_step_hat = max(0.0, level + trend)
        if i >= backtest_start:
            y_true.append(float(arr[i]))
            y_pred.append(float(one_step_hat))
        prev_level = level
        level = alpha * float(arr[i]) + (1.0 - alpha) * (level + trend)
        trend = beta * (level - prev_level) + (1.0 - beta) * trend

    # 带阻尼因子的多步外推，避免线性无限发散
    phi = 0.72
    max_upper = max(float(np.max(arr)) * 1.45, float(np.max(arr)) + 50.0)
    preds: List[int] = []
    damped_sum = 0.0
    for step in range(1, horizon_steps + 1):
        damped_sum += phi ** step
        val = level + damped_sum * trend
        if not np.isfinite(val):
            val = float(arr[-1])
        val = max(min_floor, min(max_upper, val))
        preds.append(int(round(val)))

    metrics = compute_metrics(y_true, y_pred)
    return preds, metrics
