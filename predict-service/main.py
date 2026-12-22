import logging
import re
import secrets
import time
from datetime import datetime, timedelta
from typing import List, Literal, Optional
from fastapi import FastAPI, HTTPException, Request
from pydantic import BaseModel, Field

from models.dl_gru_model import get_dl_model_meta, is_dl_model_available, predict_dl_gru
from models.ewma_model import predict_ewma
from models.mlp_nn_model import predict_neural_network

TRACE_ID_PATTERN = re.compile(r"\A[A-Za-z0-9_-]{1,64}\Z")

logger = logging.getLogger("utfp.predict")
if not logger.handlers:
    _stream_handler = logging.StreamHandler()
    _stream_handler.setFormatter(
        logging.Formatter("%(asctime)s %(levelname)s [%(name)s] %(message)s")
    )
    logger.addHandler(_stream_handler)
logger.setLevel(logging.INFO)


def _resolve_trace_id(raw_trace_id: Optional[str]) -> str:
    if raw_trace_id and TRACE_ID_PATTERN.fullmatch(raw_trace_id):
        return raw_trace_id
    return secrets.token_hex(8)


app = FastAPI(
    title="UTFP Short-term Traffic Prediction Service",
    description="城市交通流量短时预测微服务（支持 ONNX 轻量时空残差 GRU、轻量时序神经网络 MLP_NN 与 EWMA 指数平滑对比；接口保留 LSTM 参数别名向后兼容，实际由 MLP_NN 执行）",
    version="2.1.0",
)


@app.middleware("http")
async def trace_id_middleware(request: Request, call_next):
    trace_id = _resolve_trace_id(request.headers.get("x-trace-id"))
    request.state.trace_id = trace_id
    t0 = time.perf_counter()
    status_code = 500
    try:
        response = await call_next(request)
        status_code = response.status_code
        response.headers["X-Trace-Id"] = trace_id
        return response
    finally:
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        logger.info(
            "[trace=%s] method=%s path=%s status=%d elapsed_ms=%d",
            trace_id,
            request.method,
            request.url.path,
            status_code,
            elapsed_ms,
        )


class HistoryPoint(BaseModel):
    time: str = Field(..., description="时间戳，格式 YYYY-MM-DD HH:MM:SS 或 ISO")
    flow: float = Field(..., ge=0, description="车流量 (辆/h)")
    speed: Optional[float] = Field(default=None, description="可选平均车速 (km/h)；≤0 视为未采集")
    occupancy: Optional[float] = Field(default=None, description="可选车道占有率 (%)；≤0 视为未采集，>100 按 100 截断")


class PredictRequest(BaseModel):
    station_id: int
    model_name: Literal["ST_GRU", "LSTM", "MLP_NN", "EWMA"] = "MLP_NN"
    horizon_steps: int = Field(default=6, ge=1, le=24)
    history: List[HistoryPoint]
    neighbor_flows: Optional[List[float]] = Field(
        default=None,
        description="可选空间邻站流量：等长时按时间步对齐融合，非等长时按同区均值融合",
    )


class CompareRequest(BaseModel):
    station_id: int
    horizon_steps: int = Field(default=6, ge=1, le=24)
    history: List[HistoryPoint]
    neighbor_flows: Optional[List[float]] = Field(
        default=None,
        description="可选空间邻站流量：等长时按时间步对齐融合，非等长时按同区均值/压力比融合",
    )


class PredictedPoint(BaseModel):
    time: str
    flow: int


class MetricsVO(BaseModel):
    mae: float
    rmse: float
    mape: float


class ModelResultVO(BaseModel):
    predicted_series: List[PredictedPoint]
    metrics: MetricsVO


class PredictResponse(BaseModel):
    station_id: int
    model_used: str
    predicted_series: List[PredictedPoint]
    metrics: MetricsVO
    elapsed_ms: int


class CompareResponse(BaseModel):
    station_id: int
    mlp_nn: ModelResultVO
    ewma: ModelResultVO
    elapsed_ms: int


class CompareAllResponse(BaseModel):
    station_id: int
    st_gru: ModelResultVO
    st_gru_model_used: str = Field(..., description="st_gru 槽位实际执行的模型：ST_GRU，或降级时的 MLP_NN / EWMA")
    mlp_nn: ModelResultVO
    ewma: ModelResultVO
    dl_model_ready: bool
    elapsed_ms: int


def _parse_dt(s: str) -> datetime:
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S", "%Y-%m-%d %H:%M"):
        try:
            return datetime.strptime(s[:19], fmt)
        except ValueError:
            continue
    for fmt in ("%H:%M:%S", "%H:%M"):
        try:
            t = datetime.strptime(s.strip(), fmt)
            now = datetime.now()
            return now.replace(hour=t.hour, minute=t.minute, second=t.second, microsecond=0)
        except ValueError:
            continue
    return datetime.now()


def _infer_delta(timestamps: List[datetime]) -> timedelta:
    delta = timestamps[-1] - timestamps[-2] if len(timestamps) >= 2 else timedelta(minutes=15)
    if delta.total_seconds() <= 0:
        return timedelta(minutes=15)
    return delta


def _build_predicted_series(last_dt: datetime, delta: timedelta, pred_vals: List[int]) -> List[PredictedPoint]:
    series: List[PredictedPoint] = []
    cur_dt = last_dt
    for val in pred_vals:
        cur_dt = cur_dt + delta
        series.append(PredictedPoint(time=cur_dt.strftime("%H:%M"), flow=int(val)))
    return series


def _aligned_eval_steps(history_len: int) -> Optional[int]:
    """三模型共用的末尾留出回测窗口长度（受 ST_GRU 需 24 步输入窗口约束）。"""
    if history_len >= 28:
        return min(12, max(4, (history_len - 24)))
    if history_len >= 24:
        return min(12, max(4, (history_len - 8) // 5))
    return None


@app.get("/health")
def health():
    return {
        "status": "UP",
        "service": "utfp-predict-service",
        "dl_model_ready": is_dl_model_available(),
    }


@app.get("/models/info")
def models_info():
    return {
        "supported_models": ["ST_GRU", "MLP_NN", "EWMA"],
        "aliases": {"LSTM": "MLP_NN"},
        "dl_model_ready": is_dl_model_available(),
        "dl_model_meta": get_dl_model_meta(),
    }


@app.post("/predict/short-term", response_model=PredictResponse)
def predict_short_term(req: PredictRequest):
    if len(req.history) < 2:
        raise HTTPException(status_code=400, detail="历史序列至少需要 2 条记录")

    t0 = time.perf_counter()
    timestamps = [_parse_dt(p.time) for p in req.history]
    flows = [float(p.flow) for p in req.history]
    speeds = [p.speed for p in req.history]
    occupancies = [p.occupancy for p in req.history]

    if req.model_name == "EWMA":
        pred_vals, metrics = predict_ewma(flows, req.horizon_steps)
        model_used = "EWMA"
    elif req.model_name == "ST_GRU":
        # ST_GRU 在历史不足 24 步或 ONNX 不可用时会降级，model_used 如实上报实际执行的模型
        pred_vals, metrics, model_used = predict_dl_gru(
            timestamps,
            flows,
            req.horizon_steps,
            speeds=speeds,
            occupancies=occupancies,
            neighbor_flows=req.neighbor_flows,
        )
    else:
        # 兼容历史 LSTM 入参别名：实际统一由 MLP_NN 神经网络执行并如实上报 model_used="MLP_NN"
        pred_vals, metrics = predict_neural_network(
            timestamps,
            flows,
            req.horizon_steps,
            neighbor_flows=req.neighbor_flows,
            station_id=req.station_id,
        )
        model_used = "MLP_NN"

    delta = _infer_delta(timestamps)
    series = _build_predicted_series(timestamps[-1], delta, pred_vals)
    elapsed_ms = int((time.perf_counter() - t0) * 1000)

    return PredictResponse(
        station_id=req.station_id,
        model_used=model_used,
        predicted_series=series,
        metrics=MetricsVO(**metrics),
        elapsed_ms=elapsed_ms,
    )


@app.post("/predict/compare", response_model=CompareResponse)
def predict_compare(req: CompareRequest):
    if len(req.history) < 2:
        raise HTTPException(status_code=400, detail="历史序列至少需要 2 条记录")

    t0 = time.perf_counter()
    timestamps = [_parse_dt(p.time) for p in req.history]
    flows = [float(p.flow) for p in req.history]
    delta = _infer_delta(timestamps)
    eval_steps = _aligned_eval_steps(len(flows))

    mlp_vals, mlp_metrics = predict_neural_network(
        timestamps,
        flows,
        req.horizon_steps,
        neighbor_flows=req.neighbor_flows,
        eval_steps=eval_steps,
        station_id=req.station_id,
    )
    ewma_vals, ewma_metrics = predict_ewma(
        flows,
        req.horizon_steps,
        eval_steps=eval_steps,
    )

    mlp_series = _build_predicted_series(timestamps[-1], delta, mlp_vals)
    ewma_series = _build_predicted_series(timestamps[-1], delta, ewma_vals)
    elapsed_ms = int((time.perf_counter() - t0) * 1000)

    return CompareResponse(
        station_id=req.station_id,
        mlp_nn=ModelResultVO(predicted_series=mlp_series, metrics=MetricsVO(**mlp_metrics)),
        ewma=ModelResultVO(predicted_series=ewma_series, metrics=MetricsVO(**ewma_metrics)),
        elapsed_ms=elapsed_ms,
    )


@app.post("/predict/compare-models", response_model=CompareAllResponse)
def predict_compare_models(req: CompareRequest):
    """三层模型同窗口对比：ONNX 轻量时空残差 GRU vs MLP_NN vs EWMA。"""
    if len(req.history) < 2:
        raise HTTPException(status_code=400, detail="历史序列至少需要 2 条记录")

    t0 = time.perf_counter()
    timestamps = [_parse_dt(p.time) for p in req.history]
    flows = [float(p.flow) for p in req.history]
    speeds = [p.speed for p in req.history]
    occupancies = [p.occupancy for p in req.history]
    delta = _infer_delta(timestamps)
    eval_steps = _aligned_eval_steps(len(flows))

    dl_vals, dl_metrics, dl_model_used = predict_dl_gru(
        timestamps,
        flows,
        req.horizon_steps,
        speeds=speeds,
        occupancies=occupancies,
        neighbor_flows=req.neighbor_flows,
        eval_steps=eval_steps,
    )
    mlp_vals, mlp_metrics = predict_neural_network(
        timestamps,
        flows,
        req.horizon_steps,
        neighbor_flows=req.neighbor_flows,
        eval_steps=eval_steps,
        station_id=req.station_id,
    )
    ewma_vals, ewma_metrics = predict_ewma(
        flows,
        req.horizon_steps,
        eval_steps=eval_steps,
    )

    dl_series = _build_predicted_series(timestamps[-1], delta, dl_vals)
    mlp_series = _build_predicted_series(timestamps[-1], delta, mlp_vals)
    ewma_series = _build_predicted_series(timestamps[-1], delta, ewma_vals)
    elapsed_ms = int((time.perf_counter() - t0) * 1000)

    return CompareAllResponse(
        station_id=req.station_id,
        st_gru=ModelResultVO(predicted_series=dl_series, metrics=MetricsVO(**dl_metrics)),
        st_gru_model_used=dl_model_used,
        mlp_nn=ModelResultVO(predicted_series=mlp_series, metrics=MetricsVO(**mlp_metrics)),
        ewma=ModelResultVO(predicted_series=ewma_series, metrics=MetricsVO(**ewma_metrics)),
        dl_model_ready=is_dl_model_available(),
        elapsed_ms=elapsed_ms,
    )


if __name__ == "__main__":
    import uvicorn
    uvicorn.run("main:app", host="127.0.0.1", port=8001, reload=False)
