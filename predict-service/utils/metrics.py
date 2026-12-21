from typing import Sequence, Dict
import numpy as np


def compute_metrics(y_true: Sequence[float], y_pred: Sequence[float]) -> Dict[str, float]:
    """计算时空交通流量预测常用评估指标：MAE、RMSE、MAPE(%)"""
    yt = np.asarray(y_true, dtype=float)
    yp = np.asarray(y_pred, dtype=float)
    if len(yt) == 0 or len(yt) != len(yp):
        return {"mae": 0.0, "rmse": 0.0, "mape": 0.0}

    valid = np.isfinite(yt) & np.isfinite(yp)
    if not np.any(valid):
        return {"mae": 0.0, "rmse": 0.0, "mape": 0.0}
    yt = yt[valid]
    yp = yp[valid]

    abs_err = np.abs(yt - yp)
    mae = float(np.mean(abs_err))
    rmse = float(np.sqrt(np.mean((yt - yp) ** 2)))
    denom = np.maximum(np.abs(yt), 1.0)
    mape = float(np.mean(abs_err / denom) * 100.0)

    def _clean(val: float) -> float:
        return round(val, 2) if np.isfinite(val) else 0.0

    return {
        "mae": _clean(mae),
        "rmse": _clean(rmse),
        "mape": _clean(mape),
    }
