from __future__ import annotations

import json
import math
import threading
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import numpy as np

from models.ewma_model import predict_ewma
from models.mlp_nn_model import predict_neural_network
from utils.metrics import compute_metrics

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover - graceful fallback when onnxruntime is absent
    ort = None  # type: ignore[assignment]

ARTIFACT_DIR = Path(__file__).resolve().parent / "artifacts"
ONNX_MODEL_PATH = ARTIFACT_DIR / "st_gru.onnx"
META_PATH = ARTIFACT_DIR / "st_gru_meta.json"

SEQ_LEN = 24
MAX_HORIZON = 24

MODEL_ST_GRU = "ST_GRU"
MODEL_MLP_NN = "MLP_NN"
MODEL_EWMA = "EWMA"

_SESSION: Optional[Any] = None
_SESSION_INIT_TRIED = False
_SESSION_LOCK = threading.Lock()
_META_CACHE: Optional[Dict[str, Any]] = None


def _get_session() -> Optional[Any]:
    global _SESSION, _SESSION_INIT_TRIED
    if _SESSION_INIT_TRIED:
        return _SESSION
    with _SESSION_LOCK:
        if _SESSION_INIT_TRIED:
            return _SESSION
        if ort is not None and ONNX_MODEL_PATH.exists():
            try:
                opts = ort.SessionOptions()
                opts.intra_op_num_threads = 1
                opts.inter_op_num_threads = 1
                _SESSION = ort.InferenceSession(
                    str(ONNX_MODEL_PATH),
                    sess_options=opts,
                    providers=["CPUExecutionProvider"],
                )
            except Exception:
                _SESSION = None
        _SESSION_INIT_TRIED = True
    return _SESSION


def is_dl_model_available() -> bool:
    return _get_session() is not None


def get_dl_model_meta() -> Dict[str, Any]:
    global _META_CACHE
    if _META_CACHE is not None:
        return _META_CACHE
    if META_PATH.exists():
        try:
            _META_CACHE = json.loads(META_PATH.read_text(encoding="utf-8"))
            return _META_CACHE
        except Exception:
            pass
    _META_CACHE = {
        "model_name": "ST_GRU",
        "seq_len": SEQ_LEN,
        "max_horizon": MAX_HORIZON,
        "available": is_dl_model_available(),
    }
    return _META_CACHE


def _sanitize_series(values: List[float], default_fill: float = 0.0) -> np.ndarray:
    arr = np.asarray(values, dtype=np.float32)
    finite = arr[np.isfinite(arr)]
    fill = float(np.mean(finite)) if len(finite) > 0 else default_fill
    return np.maximum(0.0, np.where(np.isfinite(arr), arr, fill)).astype(np.float32)


def _is_observed(v: Optional[float]) -> bool:
    """0 / 负值视为“未采集”：库表 avg_speed / occupancy 默认 0.00，不能当作真实的停滞/空路信号。"""
    return v is not None and math.isfinite(float(v)) and float(v) > 0.0


def _prepare_optional_series(
    values: Optional[List[Optional[float]]],
    expected_len: int,
    upper: Optional[float] = None,
) -> Optional[np.ndarray]:
    if not values or len(values) != expected_len:
        return None
    valid = [float(v) for v in values if _is_observed(v)]
    # 有效观测不足一半时整体视为缺失，避免大量填充值伪造特征
    if len(valid) * 2 < expected_len:
        return None
    fill = float(np.mean(valid))
    out = np.array([float(v) if _is_observed(v) else fill for v in values], dtype=np.float32)
    if upper is not None:
        out = np.minimum(out, upper)
    return out


def _prepare_neighbor_series(
    target_flows: np.ndarray,
    neighbor_flows: Optional[List[float]],
) -> Optional[np.ndarray]:
    if not neighbor_flows:
        return None
    raw = np.asarray(neighbor_flows, dtype=np.float32)
    finite = raw[np.isfinite(raw)]
    if len(finite) == 0:
        return None
    mean_nb = float(np.maximum(0.0, np.mean(finite)))
    if len(raw) == len(target_flows):
        return np.maximum(0.0, np.where(np.isfinite(raw), raw, mean_nb)).astype(np.float32)
    # 非等长快照列表：广播同区均值作为空间基准压力
    return np.full_like(target_flows, fill_value=mean_nb, dtype=np.float32)


def _build_window_tensor(
    flows: np.ndarray,
    timestamps: List[datetime],
    speeds: Optional[np.ndarray],
    occupancies: Optional[np.ndarray],
    neighbors: Optional[np.ndarray],
) -> Tuple[np.ndarray, float, float]:
    mean_f = float(np.mean(flows))
    std_f = float(np.std(flows))
    if std_f < 15.0:
        std_f = max(15.0, abs(mean_f) * 0.08)

    flow_norm = (flows - mean_f) / std_f

    if speeds is not None:
        speed_norm = np.clip((speeds - 35.0) / 15.0, -3.0, 3.0)
    else:
        speed_norm = np.zeros_like(flow_norm)

    if occupancies is not None:
        occ_norm = np.clip((occupancies - 35.0) / 25.0, -3.0, 3.0)
    else:
        occ_norm = np.zeros_like(flow_norm)

    sin_arr = np.empty(len(flows), dtype=np.float32)
    cos_arr = np.empty(len(flows), dtype=np.float32)
    for idx, dt in enumerate(timestamps):
        minutes = dt.hour * 60 + dt.minute
        angle = 2.0 * math.pi * (minutes / 1440.0)
        sin_arr[idx] = math.sin(angle)
        cos_arr[idx] = math.cos(angle)

    if neighbors is not None:
        nb_diff_norm = np.clip((neighbors - mean_f) / std_f - flow_norm, -3.0, 3.0)
    else:
        nb_diff_norm = np.zeros_like(flow_norm)

    feats = np.stack(
        [flow_norm, speed_norm, occ_norm, sin_arr, cos_arr, nb_diff_norm],
        axis=-1,
    ).astype(np.float32)
    return feats, mean_f, std_f


def predict_dl_gru(
    timestamps: List[datetime],
    flows: List[float],
    horizon_steps: int = 6,
    speeds: Optional[List[Optional[float]]] = None,
    occupancies: Optional[List[Optional[float]]] = None,
    neighbor_flows: Optional[List[float]] = None,
    eval_steps: Optional[int] = None,
) -> Tuple[List[int], Dict[str, float], str]:
    """
    基于 ONNX Runtime 的轻量级时空残差 GRU（RevIN + 2-Layer GRU + Residual Skip）推理模型：
    - 直接一次性输出未来 1~24 步预测，无递归误差滚雪球；
    - 通过单次批量 ONNX 前向计算末尾留出窗口的真实回测 MAE / RMSE / MAPE；
    - 当历史长度不足 SEQ_LEN(24) 或 ONNX 模型不可用时，优雅回退至 MLP_NN / EWMA。

    返回 (预测值, 指标, 实际执行的模型名)，调用方必须以第三项如实上报 model_used。
    """
    n = len(flows)
    arr = _sanitize_series(flows, default_fill=500.0)
    session = _get_session()

    if n < SEQ_LEN:
        preds, metrics = predict_ewma(arr.tolist(), horizon_steps, eval_steps=eval_steps)
        return preds, metrics, MODEL_EWMA
    if session is None:
        preds, metrics = predict_neural_network(
            timestamps,
            arr.tolist(),
            horizon_steps,
            neighbor_flows=neighbor_flows,
            eval_steps=eval_steps,
        )
        return preds, metrics, MODEL_MLP_NN

    horizon = max(1, min(int(horizon_steps), MAX_HORIZON))
    min_floor = 0.0 if float(np.max(arr)) < 50.0 else 50.0
    max_upper = max(float(np.max(arr)) * 1.45, float(np.max(arr)) + 50.0)

    speed_arr = _prepare_optional_series(speeds, n)
    occ_arr = _prepare_optional_series(occupancies, n, upper=100.0)
    nb_arr = _prepare_neighbor_series(arr, neighbor_flows)

    input_name = session.get_inputs()[0].name

    # 1. 前向预测未来 horizon 步
    feat_now, mean_now, std_now = _build_window_tensor(
        arr[-SEQ_LEN:],
        timestamps[-SEQ_LEN:],
        speed_arr[-SEQ_LEN:] if speed_arr is not None else None,
        occ_arr[-SEQ_LEN:] if occ_arr is not None else None,
        nb_arr[-SEQ_LEN:] if nb_arr is not None else None,
    )
    raw_out = session.run(None, {input_name: feat_now[None, :, :]})[0][0]
    pred_vals_f = raw_out[:horizon] * std_now + mean_now
    pred_vals_f = np.where(np.isfinite(pred_vals_f), pred_vals_f, float(arr[-1]))
    pred_vals_f = np.clip(pred_vals_f, min_floor, max_upper)
    preds = [int(round(float(v))) for v in pred_vals_f]

    # 2. 末尾窗口单步留出回测（单次批量推理，与 MLP_NN / EWMA 保持同一测试窗口口径）
    max_possible_eval = n - SEQ_LEN
    if max_possible_eval >= 1:
        default_eval = min(12, max(4, max_possible_eval))
        actual_eval = min(max_possible_eval, eval_steps if (eval_steps and eval_steps > 0) else default_eval)
        batch_x = []
        means_bt = []
        stds_bt = []
        y_true_bt = []
        for idx in range(n - actual_eval, n):
            w_start = idx - SEQ_LEN
            w_feat, w_mean, w_std = _build_window_tensor(
                arr[w_start:idx],
                timestamps[w_start:idx],
                speed_arr[w_start:idx] if speed_arr is not None else None,
                occ_arr[w_start:idx] if occ_arr is not None else None,
                nb_arr[w_start:idx] if nb_arr is not None else None,
            )
            batch_x.append(w_feat)
            means_bt.append(w_mean)
            stds_bt.append(w_std)
            y_true_bt.append(float(arr[idx]))

        bt_input = np.asarray(batch_x, dtype=np.float32)
        bt_out = session.run(None, {input_name: bt_input})[0][:, 0]
        bt_pred = bt_out * np.asarray(stds_bt, dtype=np.float32) + np.asarray(means_bt, dtype=np.float32)
        bt_pred = np.clip(np.where(np.isfinite(bt_pred), bt_pred, y_true_bt), min_floor, max_upper)
        metrics = compute_metrics(y_true_bt, bt_pred)
    else:
        # 恰好只有 24 条数据时无法切出留出单步点，使用 EWMA 一步滚动指标兜底
        _, metrics = predict_ewma(arr.tolist(), horizon, eval_steps=eval_steps)

    return preds, metrics, MODEL_ST_GRU
