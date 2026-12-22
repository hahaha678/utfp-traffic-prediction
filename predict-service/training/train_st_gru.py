#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
UTFP 轻量级时空残差 GRU (RevIN + Residual ST-GRU) 离线训练与 ONNX 导出脚本。

设计目标：
1. 训练/推理分离：离线使用 PyTorch 训练，导出轻量 ONNX 权重（< 300KB）；
   线上 predict-service 仅需 onnxruntime（CPU 推理 1~5ms），无需部署 PyTorch。
2. 通用跨站点泛化：输入窗口内执行 RevIN（可逆实例归一化），单个预训练模型即可
   适配任意流量量级的监测卡口（含新录入卡口与 PeMS08 传感器）。
3. 多变量时空融合：输入 6 维特征 [flow_norm, speed_norm, occ_norm, sin_tod, cos_tod, neighbor_diff_norm]，
   一次性直接输出未来 24 步（Direct Multi-Step），消除递归滚动误差累积。

用法示例：
    # 训练依赖（PyTorch / onnx）不进入线上镜像，单独安装：
    pip install -r predict-service/training/requirements-train.txt

    # 使用内置多工况城市交通流仿真数据训练并导出 ONNX（约 15~30 秒）
    python predict-service/training/train_st_gru.py

    # 结合 convert_pems.py 转换后的 PeMS08 CSV 联合训练
    python predict-service/training/train_st_gru.py --csv utfp_import.csv --epochs 35

注意：默认产物仅使用合成数据训练，st_gru_meta.json 中的 val_metrics 是合成数据同分布验证集上的指标，
不代表真实卡口数据上的预测精度，不应作为对外效果结论引用。
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import os
import sys
import time
from collections import defaultdict
from datetime import datetime, timedelta
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import numpy as np
import torch
import torch.nn as nn
from torch.utils.data import DataLoader, TensorDataset

SCRIPT_DIR = Path(__file__).resolve().parent
SERVICE_ROOT = SCRIPT_DIR.parent
DEFAULT_ARTIFACT_DIR = SERVICE_ROOT / "models" / "artifacts"

SEQ_LEN = 24
MAX_HORIZON = 24
INPUT_DIM = 6
HIDDEN_SIZE = 48
NUM_LAYERS = 2


class LightweightSTGRU(nn.Module):
    """
    轻量级时空残差 GRU：
    - 2 层 GRU 提取时序演变与早晚高峰周期特征
    - DLinear 风格线性残差跳连（skip）稳定短期局部趋势
    - 输出相对窗口末值的归一化增量，再叠加上末值，保证衔接平滑
    """

    def __init__(
        self,
        input_dim: int = INPUT_DIM,
        hidden_size: int = HIDDEN_SIZE,
        num_layers: int = NUM_LAYERS,
        seq_len: int = SEQ_LEN,
        horizon: int = MAX_HORIZON,
        dropout: float = 0.1,
    ) -> None:
        super().__init__()
        self.seq_len = seq_len
        self.horizon = horizon
        self.gru = nn.GRU(
            input_size=input_dim,
            hidden_size=hidden_size,
            num_layers=num_layers,
            batch_first=True,
            dropout=dropout if num_layers > 1 else 0.0,
        )
        self.head = nn.Sequential(
            nn.Linear(hidden_size, 32),
            nn.GELU(),
            nn.Linear(32, horizon),
        )
        self.skip = nn.Linear(seq_len, horizon)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: (B, SEQ_LEN, 6), channel 0 is RevIN-normalized flow
        flow_seq = x[:, :, 0]
        last_flow = flow_seq[:, -1:]  # (B, 1)
        gru_out, _ = self.gru(x)
        delta_gru = self.head(gru_out[:, -1, :])  # (B, HORIZON)
        delta_skip = self.skip(flow_seq - last_flow)  # (B, HORIZON)
        return last_flow + delta_gru + 0.3 * delta_skip


def _time_cyc(dt: datetime) -> Tuple[float, float]:
    minutes = dt.hour * 60 + dt.minute
    angle = 2.0 * math.pi * (minutes / 1440.0)
    return math.sin(angle), math.cos(angle)


def build_window_tensor(
    flows: np.ndarray,
    timestamps: List[datetime],
    speeds: Optional[np.ndarray] = None,
    occupancies: Optional[np.ndarray] = None,
    neighbor_flows: Optional[np.ndarray] = None,
) -> Tuple[np.ndarray, float, float]:
    """
    将长度 == SEQ_LEN 的单窗口多变量序列转换为 (SEQ_LEN, 6) 归一化特征，
    并返回用于反归一化的 (mean, std)。
    """
    mean_f = float(np.mean(flows))
    std_f = float(np.std(flows))
    if std_f < 15.0:
        std_f = max(15.0, abs(mean_f) * 0.08, 15.0)

    flow_norm = (flows - mean_f) / std_f

    if speeds is not None and len(speeds) == len(flows):
        speed_norm = np.clip((speeds - 35.0) / 15.0, -3.0, 3.0)
    else:
        speed_norm = np.zeros_like(flow_norm)

    if occupancies is not None and len(occupancies) == len(flows):
        occ_norm = np.clip((occupancies - 35.0) / 25.0, -3.0, 3.0)
    else:
        occ_norm = np.zeros_like(flow_norm)

    sin_arr = np.empty(len(flows), dtype=np.float32)
    cos_arr = np.empty(len(flows), dtype=np.float32)
    for idx, dt in enumerate(timestamps):
        s_val, c_val = _time_cyc(dt)
        sin_arr[idx] = s_val
        cos_arr[idx] = c_val

    if neighbor_flows is not None and len(neighbor_flows) == len(flows):
        nb_diff_norm = np.clip((neighbor_flows - mean_f) / std_f - flow_norm, -3.0, 3.0)
    else:
        nb_diff_norm = np.zeros_like(flow_norm)

    feats = np.stack(
        [flow_norm, speed_norm, occ_norm, sin_arr, cos_arr, nb_diff_norm],
        axis=-1,
    ).astype(np.float32)
    return feats, mean_f, std_f


def _generate_synthetic_series(
    num_stations: int = 24,
    days: int = 10,
    seed: int = 42,
) -> List[Dict[str, object]]:
    """生成贴近城市主干道（含早晚双峰、工作日/周末差异、偶发拥堵与邻站联动）的 15min 多变量序列。"""
    rng = np.random.default_rng(seed)
    steps_per_day = 96
    total_steps = days * steps_per_day
    start_dt = datetime(2026, 12, 1, 0, 0, 0)
    timestamps = [start_dt + timedelta(minutes=15 * i) for i in range(total_steps)]

    series_list: List[Dict[str, object]] = []
    for st_idx in range(num_stations):
        base_flow = rng.uniform(280.0, 1450.0)
        am_peak = rng.uniform(350.0, 950.0)
        pm_peak = rng.uniform(400.0, 1050.0)
        am_center = rng.uniform(7.5, 8.7)
        pm_center = rng.uniform(17.2, 18.6)
        am_width = rng.uniform(1.1, 1.8)
        pm_width = rng.uniform(1.3, 2.2)
        midday_bump = rng.uniform(80.0, 260.0)
        noise_scale = rng.uniform(18.0, 55.0)
        use_harmonic = (st_idx % 4 == 0)

        flows = np.zeros(total_steps, dtype=np.float32)
        neighbors = np.zeros(total_steps, dtype=np.float32)

        # 生成缓慢漂移的 AR(1) 扰动模拟天气/偶发事件
        ar_noise = 0.0
        nb_ar = 0.0
        for t in range(total_steps):
            dt = timestamps[t]
            hour = dt.hour + dt.minute / 60.0
            is_weekend = 1.0 if dt.weekday() >= 5 else 0.0
            day_scale = 0.84 if is_weekend else 1.0

            am_curve = am_peak * math.exp(-0.5 * ((hour - am_center) / am_width) ** 2)
            pm_curve = pm_peak * math.exp(-0.5 * ((hour - pm_center) / pm_width) ** 2)
            mid_curve = midday_bump * math.exp(-0.5 * ((hour - 12.8) / 2.2) ** 2)
            night_dip = -0.35 * base_flow * math.exp(-0.5 * ((min(hour, 24.0 - hour)) / 2.6) ** 2)

            ar_noise = 0.72 * ar_noise + float(rng.normal(0.0, noise_scale * 0.55))
            nb_ar = 0.78 * nb_ar + float(rng.normal(0.0, noise_scale * 0.65))

            raw_val = (base_flow + am_curve + pm_curve + mid_curve + night_dip) * day_scale
            if use_harmonic:
                # 叠加平滑短周期波，提高对测试集/非典型周期的泛化
                raw_val += 0.15 * base_flow * math.sin(2.0 * math.pi * t / 24.0)

            nb_val = max(60.0, raw_val * rng.uniform(0.92, 1.08) + nb_ar)
            # 模拟轻微邻站上游传导（1 步滞后）
            lag_spill = 0.10 * (neighbors[t - 1] - raw_val) if t > 0 else 0.0
            val = max(50.0, raw_val + ar_noise + lag_spill)

            flows[t] = val
            neighbors[t] = nb_val

        # 由交通流基本图耦合生成车速与占有率
        cap = max(float(np.percentile(flows, 95)), 600.0)
        load = np.clip(flows / cap, 0.0, 1.35)
        speeds = np.clip(
            52.0 - 30.0 * (load ** 1.6) + rng.normal(0.0, 1.8, size=total_steps),
            8.0,
            65.0,
        ).astype(np.float32)
        occupancies = np.clip(
            10.0 + 68.0 * (load ** 1.3) + rng.normal(0.0, 2.5, size=total_steps),
            2.0,
            96.0,
        ).astype(np.float32)

        series_list.append(
            {
                "timestamps": timestamps,
                "flows": flows,
                "speeds": speeds,
                "occupancies": occupancies,
                "neighbors": neighbors,
            }
        )
    return series_list


def _load_utfp_csv(csv_path: Path) -> List[Dict[str, object]]:
    """读取 UTFP 标准导入格式 CSV（station_code,record_time,flow_count,avg_speed,occupancy）。"""
    grouped: Dict[str, List[Tuple[datetime, float, float, float]]] = defaultdict(list)
    with csv_path.open("r", encoding="utf-8-sig", newline="") as fh:
        reader = csv.DictReader(fh)
        for row in reader:
            code = (row.get("station_code") or "").strip()
            t_str = (row.get("record_time") or "").strip()
            if not code or not t_str:
                continue
            try:
                dt = datetime.strptime(t_str[:19], "%Y-%m-%d %H:%M:%S")
                flow = float(row["flow_count"])
                speed = float(row.get("avg_speed") or 35.0)
                occ = float(row.get("occupancy") or 35.0)
            except (ValueError, KeyError):
                continue
            grouped[code].append((dt, flow, speed, occ))

    series_list: List[Dict[str, object]] = []
    for code, rows in grouped.items():
        rows.sort(key=lambda x: x[0])
        if len(rows) < SEQ_LEN + MAX_HORIZON + 4:
            continue
        series_list.append(
            {
                "station_code": code,
                "timestamps": [r[0] for r in rows],
                "flows": np.asarray([r[1] for r in rows], dtype=np.float32),
                "speeds": np.asarray([r[2] for r in rows], dtype=np.float32),
                "occupancies": np.asarray([r[3] for r in rows], dtype=np.float32),
                "neighbors": None,
            }
        )
    return series_list


def _build_samples(
    series_list: List[Dict[str, object]],
    stride: int = 2,
    drop_aux_prob: float = 0.25,
    seed: int = 42,
) -> Tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """
    构造训练/验证样本。随机按 drop_aux_prob 屏蔽 speed/occupancy/neighbor 通道，
    使模型在仅传入 flow 的单变量调用场景下也能保持高精度。
    """
    rng = np.random.default_rng(seed)
    X_all, y_all, mean_all, std_all = [], [], [], []
    for item in series_list:
        ts = item["timestamps"]
        flows = item["flows"]
        speeds = item["speeds"]
        occs = item["occupancies"]
        nbs = item["neighbors"]
        n = len(flows)
        for i in range(0, n - SEQ_LEN - MAX_HORIZON + 1, stride):
            win_f = flows[i : i + SEQ_LEN]
            win_ts = ts[i : i + SEQ_LEN]
            use_aux = rng.random() >= drop_aux_prob
            win_s = speeds[i : i + SEQ_LEN] if (use_aux and speeds is not None) else None
            win_o = occs[i : i + SEQ_LEN] if (use_aux and occs is not None) else None
            win_nb = nbs[i : i + SEQ_LEN] if (use_aux and nbs is not None) else None

            feat, mean_f, std_f = build_window_tensor(win_f, win_ts, win_s, win_o, win_nb)
            target_raw = flows[i + SEQ_LEN : i + SEQ_LEN + MAX_HORIZON]
            target_norm = ((target_raw - mean_f) / std_f).astype(np.float32)

            X_all.append(feat)
            y_all.append(target_norm)
            mean_all.append(mean_f)
            std_all.append(std_f)

    return (
        np.asarray(X_all, dtype=np.float32),
        np.asarray(y_all, dtype=np.float32),
        np.asarray(mean_all, dtype=np.float32),
        np.asarray(std_all, dtype=np.float32),
    )


def train_and_export(
    output_dir: Path = DEFAULT_ARTIFACT_DIR,
    csv_path: Optional[Path] = None,
    epochs: int = 24,
    batch_size: int = 128,
    lr: float = 2.5e-3,
    seed: int = 42,
) -> Dict[str, object]:
    t0 = time.perf_counter()
    torch.manual_seed(seed)
    np.random.seed(seed)

    series = _generate_synthetic_series(num_stations=24, days=10, seed=seed)
    data_source = "synthetic_urban_bimodal_24st_10d"
    if csv_path is not None and csv_path.exists():
        csv_series = _load_utfp_csv(csv_path)
        if csv_series:
            series.extend(csv_series)
            data_source += f"+csv({csv_path.name}:{len(csv_series)}st)"

    # 按时间轴末尾 20% 切分验证集（防时间穿越）
    train_series, val_series = [], []
    for item in series:
        n = len(item["flows"])
        split = int(n * 0.8)
        train_series.append(
            {
                "timestamps": item["timestamps"][:split],
                "flows": item["flows"][:split],
                "speeds": item["speeds"][:split] if item["speeds"] is not None else None,
                "occupancies": item["occupancies"][:split] if item["occupancies"] is not None else None,
                "neighbors": item["neighbors"][:split] if item["neighbors"] is not None else None,
            }
        )
        val_series.append(
            {
                "timestamps": item["timestamps"][split:],
                "flows": item["flows"][split:],
                "speeds": item["speeds"][split:] if item["speeds"] is not None else None,
                "occupancies": item["occupancies"][split:] if item["occupancies"] is not None else None,
                "neighbors": item["neighbors"][split:] if item["neighbors"] is not None else None,
            }
        )

    X_train, y_train, _, _ = _build_samples(train_series, stride=2, drop_aux_prob=0.25, seed=seed)
    X_val, y_val, val_means, val_stds = _build_samples(val_series, stride=3, drop_aux_prob=0.0, seed=seed + 1)

    train_loader = DataLoader(
        TensorDataset(torch.from_numpy(X_train), torch.from_numpy(y_train)),
        batch_size=batch_size,
        shuffle=True,
    )

    model = LightweightSTGRU()
    param_count = sum(p.numel() for p in model.parameters())
    optimizer = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=1e-4)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=epochs, eta_min=2e-4)
    criterion = nn.SmoothL1Loss(beta=0.5)

    # 对近期步长（1~6 步）赋予略高权重，兼顾短时精度与 6 小时趋势
    step_weights = torch.linspace(1.3, 0.75, steps=MAX_HORIZON)

    X_val_t = torch.from_numpy(X_val)
    y_val_t = torch.from_numpy(y_val)
    best_val_loss = float("inf")
    best_state = None

    for epoch in range(1, epochs + 1):
        model.train()
        for xb, yb in train_loader:
            optimizer.zero_grad()
            pred = model(xb)
            loss = (nn.functional.smooth_l1_loss(pred, yb, beta=0.5, reduction="none") * step_weights).mean()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
        scheduler.step()

        model.eval()
        with torch.no_grad():
            val_pred = model(X_val_t)
            val_loss = float(criterion(val_pred, y_val_t).item())
        if val_loss < best_val_loss:
            best_val_loss = val_loss
            best_state = {k: v.detach().cpu().clone() for k, v in model.state_dict().items()}
        if epoch == 1 or epoch % 6 == 0 or epoch == epochs:
            print(f"[Epoch {epoch:02d}/{epochs}] val_smooth_l1={val_loss:.4f}")

    if best_state is not None:
        model.load_state_dict(best_state)
    model.eval()

    # 计算反归一化后的多步验证指标（1 步 / 6 步 / 12 步）
    with torch.no_grad():
        val_pred_norm = model(X_val_t).numpy()
    val_pred_raw = val_pred_norm * val_stds[:, None] + val_means[:, None]
    val_true_raw = y_val * val_stds[:, None] + val_means[:, None]

    def _horizon_metrics(h: int) -> Dict[str, float]:
        yt = val_true_raw[:, :h].reshape(-1)
        yp = np.maximum(0.0, val_pred_raw[:, :h].reshape(-1))
        abs_err = np.abs(yt - yp)
        mae = round(float(np.mean(abs_err)), 2)
        rmse = round(float(np.sqrt(np.mean((yt - yp) ** 2))), 2)
        mape = round(float(np.mean(abs_err / np.maximum(np.abs(yt), 1.0)) * 100.0), 2)
        return {"mae": mae, "rmse": rmse, "mape": mape}

    eval_summary = {
        "step_1_15min": _horizon_metrics(1),
        "step_6_90min": _horizon_metrics(6),
        "step_12_180min": _horizon_metrics(12),
    }

    output_dir.mkdir(parents=True, exist_ok=True)
    onnx_path = output_dir / "st_gru.onnx"
    meta_path = output_dir / "st_gru_meta.json"

    dummy_input = torch.zeros(1, SEQ_LEN, INPUT_DIM, dtype=torch.float32)
    torch.onnx.export(
        model,
        dummy_input,
        str(onnx_path),
        export_params=True,
        opset_version=17,
        do_constant_folding=True,
        input_names=["input"],
        output_names=["output"],
        dynamic_axes={"input": {0: "batch_size"}, "output": {0: "batch_size"}},
        dynamo=False,
    )

    elapsed_s = round(time.perf_counter() - t0, 2)
    onnx_size_kb = round(onnx_path.stat().st_size / 1024.0, 2)
    meta = {
        "model_name": "ST_GRU",
        "architecture": "RevIN + 2-Layer GRU(48) + Residual Linear Skip (Direct Multi-Step)",
        "seq_len": SEQ_LEN,
        "max_horizon": MAX_HORIZON,
        "input_dim": INPUT_DIM,
        "input_features": [
            "flow_norm",
            "speed_norm",
            "occ_norm",
            "sin_tod",
            "cos_tod",
            "neighbor_diff_norm",
        ],
        "param_count": int(param_count),
        "onnx_size_kb": onnx_size_kb,
        "data_source": data_source,
        "train_samples": int(len(X_train)),
        "val_samples": int(len(X_val)),
        "epochs": epochs,
        "val_metrics": eval_summary,
        "evaluation_note": "val_metrics computed on held-out tail of training data source; synthetic-only data does not reflect real-station accuracy",
        "trained_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "train_elapsed_s": elapsed_s,
    }
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Exported {onnx_path} ({onnx_size_kb} KB, params={param_count}) in {elapsed_s}s")
    print("Validation metrics:", json.dumps(eval_summary, ensure_ascii=False))
    return meta


def main() -> None:
    parser = argparse.ArgumentParser(description="Train and export UTFP lightweight ST-GRU to ONNX")
    parser.add_argument("--csv", type=str, default=None, help="Optional UTFP-format CSV (e.g. from convert_pems.py)")
    parser.add_argument("--epochs", type=int, default=24)
    parser.add_argument("--batch-size", type=int, default=128)
    parser.add_argument("--lr", type=float, default=2.5e-3)
    parser.add_argument("--output-dir", type=str, default=str(DEFAULT_ARTIFACT_DIR))
    args = parser.parse_args()

    train_and_export(
        output_dir=Path(args.output_dir),
        csv_path=Path(args.csv) if args.csv else None,
        epochs=args.epochs,
        batch_size=args.batch_size,
        lr=args.lr,
    )


if __name__ == "__main__":
    main()
