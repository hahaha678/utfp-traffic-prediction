from typing import List, Tuple, Dict, Optional
from datetime import datetime, timedelta
import warnings
import numpy as np
from sklearn.exceptions import ConvergenceWarning
from sklearn.neural_network import MLPRegressor
from sklearn.preprocessing import StandardScaler
from utils.metrics import compute_metrics
from models.ewma_model import predict_ewma


def _time_features(dt: datetime) -> List[float]:
    minutes = dt.hour * 60 + dt.minute
    angle = 2.0 * np.pi * (minutes / 1440.0)
    return [float(np.sin(angle)), float(np.cos(angle))]


def _sanitize_series(values: List[float], default_fill: float = 0.0) -> np.ndarray:
    arr = np.asarray(values, dtype=float)
    finite = arr[np.isfinite(arr)]
    fill = float(np.mean(finite)) if len(finite) > 0 else default_fill
    return np.maximum(0.0, np.where(np.isfinite(arr), arr, fill))


def _prepare_neighbor_context(
    target_arr: np.ndarray,
    neighbor_flows: Optional[List[float]],
) -> Tuple[str, Optional[np.ndarray], float, float]:
    """
    解析相邻站点空间特征：
    - mode="none": 无有效相邻数据
    - mode="aligned": 与 history 等长的时间对齐相邻流量序列
    - mode="summary": 非等长（如同区兄弟站点最新流量快照），计算均值与压力比
    返回: (mode, aligned_arr, mean_nb, pressure_ratio)
    """
    if not neighbor_flows:
        return "none", None, 0.0, 1.0

    raw = np.asarray(neighbor_flows, dtype=float)
    finite = raw[np.isfinite(raw)]
    if len(finite) == 0:
        return "none", None, 0.0, 1.0

    if len(raw) == len(target_arr):
        mean_nb = float(np.maximum(0.0, np.mean(finite)))
        aligned = np.maximum(0.0, np.where(np.isfinite(raw), raw, mean_nb))
        return "aligned", aligned, mean_nb, 1.0

    mean_nb = float(np.maximum(0.0, np.mean(finite)))
    recent_target = float(np.mean(target_arr[-min(4, len(target_arr)) :]))
    pressure_ratio = mean_nb / max(recent_target, 50.0)
    return "summary", None, mean_nb, float(pressure_ratio)


def predict_neural_network(
    timestamps: List[datetime],
    flows: List[float],
    horizon_steps: int = 6,
    window_size: int = 8,
    neighbor_flows: Optional[List[float]] = None,
    eval_steps: Optional[int] = None,
) -> Tuple[List[int], Dict[str, float]]:
    """
    轻量时序神经网络预测模型（滑动窗口特征 + 周期时间编码 + 可选空间邻站融合 + MLP 神经网络）
    - 当历史样本充足（>= 24 条）时在线拟合 MLPRegressor，并做留出回测评估 MAE/RMSE/MAPE
    - 支持两种 neighbor_flows 空间特征融合模式：
      1) 与 history 等长：逐时间步对齐写入 MLP 输入特征列，并在递归预测中延续末值/均值
      2) 非等长快照列表：计算同区邻站均值与相对压力比，融入 MLP 特征并对预测结果做有界温和修正
    - 样本不足或异常时自动回退至 EWMA
    """
    n = len(flows)
    arr = _sanitize_series(flows, default_fill=500.0)
    if n < max(24, window_size + 8):
        return predict_ewma(arr.tolist(), horizon_steps)

    min_floor = 0.0 if float(np.max(arr)) < 50.0 else 50.0
    max_upper = max(float(np.max(arr)) * 1.45, float(np.max(arr)) + 50.0)

    spatial_mode, aligned_nb, mean_nb, pressure_ratio = _prepare_neighbor_context(arr, neighbor_flows)
    use_time_cyc = n >= 120  # 超过 1.25 天历史数据时启用周期时间编码，避免单日留出验证集时段分布外推

    def _build_features(win_vals: List[float], dt: datetime, nb_win: Optional[List[float]]) -> List[float]:
        last_v = win_vals[-1]
        diffs = [win_vals[k] - win_vals[k - 1] for k in range(1, len(win_vals))]
        ma_short = float(np.mean(win_vals[-3:]))
        ma_long = float(np.mean(win_vals))
        momentum = ma_short - ma_long
        t_feat = _time_features(dt) if use_time_cyc else []
        if spatial_mode == "aligned" and nb_win is not None:
            s_feat = [nb_win[-1] - nb_win[-2], float(np.mean(nb_win[-3:])) - float(np.mean(nb_win))]
        elif spatial_mode == "summary":
            s_feat = [(last_v - mean_nb) / max(mean_nb, 50.0)]
        else:
            s_feat = []
        return [last_v, ma_short, momentum] + diffs + t_feat + s_feat

    X_list, y_diff_list, base_list = [], [], []
    for i in range(window_size, n):
        win = arr[i - window_size : i].tolist()
        nb_win = aligned_nb[i - window_size : i].tolist() if (spatial_mode == "aligned" and aligned_nb is not None) else None
        X_list.append(_build_features(win, timestamps[i], nb_win))
        base_list.append(float(arr[i - 1]))
        y_diff_list.append(float(arr[i] - arr[i - 1]))

    X = np.asarray(X_list, dtype=float)
    y_diff = np.asarray(y_diff_list, dtype=float)
    bases = np.asarray(base_list, dtype=float)

    if eval_steps is not None and eval_steps > 0:
        val_size = min(max(1, len(X) - 4), int(eval_steps))
    else:
        val_size = min(12, max(4, len(X) // 5))
    X_train, y_train = X[:-val_size], y_diff[:-val_size]
    X_val, y_val_true = X[-val_size:], bases[-val_size:] + y_diff[-val_size:]
    val_bases = bases[-val_size:]

    try:
        scaler_x = StandardScaler()
        scaler_y = StandardScaler()
        X_train_s = scaler_x.fit_transform(X_train)
        y_train_s = scaler_y.fit_transform(y_train.reshape(-1, 1)).ravel()
        X_val_s = scaler_x.transform(X_val)

        model = MLPRegressor(
            hidden_layer_sizes=(16, 8),
            activation="tanh",
            solver="lbfgs",
            alpha=3.0,
            max_iter=500,
            random_state=42,
        )
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", ConvergenceWarning)
            model.fit(X_train_s, y_train_s)
            val_diff_s = model.predict(X_val_s).reshape(-1, 1)
            val_diff = scaler_y.inverse_transform(val_diff_s).ravel()
            val_pred = val_bases + np.where(np.isfinite(val_diff), val_diff, 0.0)
            val_pred = np.clip(val_pred, min_floor, max_upper)
            metrics = compute_metrics(y_val_true, val_pred)

            # 使用全部历史序列重训以拟合最新拐点趋势
            X_all_s = scaler_x.fit_transform(X)
            y_all_s = scaler_y.fit_transform(y_diff.reshape(-1, 1)).ravel()
            model.fit(X_all_s, y_all_s)
    except Exception:
        return predict_ewma(arr.tolist(), horizon_steps)

    # 推断采样步长（默认 15 分钟）
    delta = timestamps[-1] - timestamps[-2] if len(timestamps) >= 2 else timedelta(minutes=15)
    if delta.total_seconds() <= 0:
        delta = timedelta(minutes=15)

    # 递归多步滚动预测
    cur_window = arr[-window_size:].tolist()
    cur_dt = timestamps[-1]

    if spatial_mode == "aligned" and aligned_nb is not None:
        nb_window = aligned_nb[-window_size:].tolist()
        carry_nb = float(0.7 * aligned_nb[-1] + 0.3 * np.mean(aligned_nb[-min(4, len(aligned_nb)) :]))
    else:
        nb_window = []
        carry_nb = 0.0

    # 对非等长邻站快照施加有界温和的空间外溢修正系数（±10% 内）
    summary_adj = 1.0
    if spatial_mode == "summary":
        summary_adj = 1.0 + float(np.clip((pressure_ratio - 1.0) * 0.12, -0.10, 0.10))

    preds: List[int] = []
    for step in range(1, horizon_steps + 1):
        cur_dt = cur_dt + delta
        feat_vec = _build_features(cur_window, cur_dt, nb_window if spatial_mode == "aligned" else None)
        feat = np.asarray([feat_vec], dtype=float)
        diff_s = model.predict(scaler_x.transform(feat)).reshape(-1, 1)
        pred_diff = float(scaler_y.inverse_transform(diff_s).ravel()[0])
        if not np.isfinite(pred_diff):
            pred_diff = 0.0
        nxt = float(cur_window[-1]) + pred_diff * (0.88 ** (step - 1))

        if spatial_mode == "summary":
            step_weight = 0.6 + 0.4 * (step / max(horizon_steps, 1))
            step_adj = 1.0 + (summary_adj - 1.0) * step_weight
            nxt = nxt * step_adj

        nxt = max(min_floor, min(max_upper, nxt))
        preds.append(int(round(nxt)))
        cur_window = cur_window[1:] + [nxt]
        if spatial_mode == "aligned" and aligned_nb is not None:
            nb_window = nb_window[1:] + [carry_nb]

    return preds, metrics
