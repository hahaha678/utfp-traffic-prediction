import asyncio
import json
import math
import os
import re
import sys
import unittest
from datetime import datetime, timedelta
from typing import Any, Dict, List, Optional, Tuple
from unittest import mock

SERVICE_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if SERVICE_ROOT not in sys.path:
    sys.path.insert(0, SERVICE_ROOT)

from sklearn.neural_network import MLPRegressor  # noqa: E402

from main import app  # noqa: E402
from models.mlp_nn_model import (  # noqa: E402
    DEFAULT_MLP_CACHE_MAXSIZE,
    DEFAULT_MLP_CACHE_TTL_SEC,
    clear_mlp_cache,
    configure_mlp_cache,
    get_mlp_cache_stats,
    predict_neural_network,
)

HH_MM_RE = re.compile(r"^\d{2}:\d{2}$")
HEX_16_RE = re.compile(r"\A[0-9a-f]{16}\Z")


def _asgi_request(
    method: str,
    path: str,
    json_body: Optional[Dict[str, Any]] = None,
    headers: Optional[Dict[str, str]] = None,
) -> Tuple[int, Dict[str, Any], Dict[str, str]]:
    """Invoke the FastAPI ASGI app directly without requiring httpx or pytest."""
    body_bytes = b""
    raw_headers = [(b"host", b"testserver")]
    if json_body is not None:
        body_bytes = json.dumps(json_body).encode("utf-8")
        raw_headers.append((b"content-type", b"application/json"))
        raw_headers.append((b"content-length", str(len(body_bytes)).encode("ascii")))
    if headers:
        for key, value in headers.items():
            raw_headers.append((key.lower().encode("latin-1"), value.encode("utf-8")))

    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": method.upper(),
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("ascii"),
        "query_string": b"",
        "headers": raw_headers,
        "client": ("127.0.0.1", 12345),
        "server": ("testserver", 80),
    }

    sent = False
    status_code = 500
    response_headers: Dict[str, str] = {}
    response_chunks: List[bytes] = []

    async def receive() -> Dict[str, Any]:
        nonlocal sent
        if not sent:
            sent = True
            return {"type": "http.request", "body": body_bytes, "more_body": False}
        return {"type": "http.disconnect"}

    async def send(message: Dict[str, Any]) -> None:
        nonlocal status_code
        if message["type"] == "http.response.start":
            status_code = message["status"]
            for k, v in message.get("headers", []):
                response_headers[k.decode("latin-1").lower()] = v.decode("latin-1")
        elif message["type"] == "http.response.body":
            chunk = message.get("body", b"")
            if chunk:
                response_chunks.append(chunk)

    asyncio.run(app(scope, receive, send))
    raw_text = b"".join(response_chunks).decode("utf-8")
    payload = json.loads(raw_text) if raw_text else {}
    return status_code, payload, response_headers


def _make_history(
    count: int = 36,
    step_minutes: int = 15,
    start: str = "2026-12-20 06:00:00",
    base: float = 900.0,
    amp: float = 350.0,
) -> List[Dict[str, Any]]:
    t0 = datetime.strptime(start, "%Y-%m-%d %H:%M:%S")
    history: List[Dict[str, Any]] = []
    for i in range(count):
        dt = t0 + timedelta(minutes=i * step_minutes)
        wave = amp * math.sin(2.0 * math.pi * i / 24.0)
        ripple = 35.0 * math.cos(2.0 * math.pi * i / 6.0)
        flow = max(120.0, round(base + wave + ripple, 1))
        history.append({"time": dt.strftime("%Y-%m-%d %H:%M:%S"), "flow": flow})
    return history


class PredictServiceTest(unittest.TestCase):
    def _assert_metrics_valid(self, metrics: Dict[str, Any]) -> None:
        self.assertEqual(set(metrics.keys()), {"mae", "rmse", "mape"})
        for key in ("mae", "rmse", "mape"):
            val = metrics[key]
            self.assertIsInstance(val, (int, float))
            self.assertTrue(math.isfinite(val), f"{key} is not finite: {val}")
            self.assertGreaterEqual(val, 0.0, f"{key} should be >= 0: {val}")

    def _assert_series_valid(self, series: List[Dict[str, Any]], expected_len: int) -> None:
        self.assertEqual(len(series), expected_len)
        for pt in series:
            self.assertEqual(set(pt.keys()), {"time", "flow"})
            self.assertRegex(pt["time"], HH_MM_RE)
            self.assertIsInstance(pt["flow"], int)
            self.assertGreaterEqual(pt["flow"], 0)

    def test_health(self) -> None:
        status, body, _ = _asgi_request("GET", "/health")
        self.assertEqual(status, 200)
        self.assertEqual(body.get("status"), "UP")
        self.assertEqual(body.get("service"), "utfp-predict-service")

    def test_short_term_mlp_nn_and_ewma(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        for model_name in ("MLP_NN", "EWMA"):
            status, body, _ = _asgi_request(
                "POST",
                "/predict/short-term",
                {
                    "station_id": 1,
                    "model_name": model_name,
                    "horizon_steps": 6,
                    "history": history,
                },
            )
            self.assertEqual(status, 200)
            self.assertEqual(body["station_id"], 1)
            self.assertEqual(body["model_used"], model_name)
            self._assert_series_valid(body["predicted_series"], 6)
            self._assert_metrics_valid(body["metrics"])
            self.assertIsInstance(body["elapsed_ms"], int)
            self.assertGreaterEqual(body["elapsed_ms"], 0)

    def test_short_term_lstm_alias_reports_mlp_nn(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        status, body, _ = _asgi_request(
            "POST",
            "/predict/short-term",
            {
                "station_id": 1,
                "model_name": "LSTM",
                "horizon_steps": 6,
                "history": history,
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(body["station_id"], 1)
        self.assertEqual(body["model_used"], "MLP_NN")
        self._assert_series_valid(body["predicted_series"], 6)
        self._assert_metrics_valid(body["metrics"])

    def test_compare_without_neighbor_flows(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        status, body, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 101,
                "horizon_steps": 6,
                "history": history,
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(set(body.keys()), {"station_id", "mlp_nn", "ewma", "elapsed_ms"})
        self.assertEqual(body["station_id"], 101)
        self.assertIsInstance(body["elapsed_ms"], int)
        self.assertGreaterEqual(body["elapsed_ms"], 0)

        for key in ("mlp_nn", "ewma"):
            model_res = body[key]
            self.assertEqual(set(model_res.keys()), {"predicted_series", "metrics"})
            self._assert_series_valid(model_res["predicted_series"], 6)
            self._assert_metrics_valid(model_res["metrics"])

        # Same future timestamps for both models (15-min step after 14:45 -> 15:00 .. 16:15)
        mlp_times = [p["time"] for p in body["mlp_nn"]["predicted_series"]]
        ewma_times = [p["time"] for p in body["ewma"]["predicted_series"]]
        self.assertEqual(mlp_times, ewma_times)
        self.assertEqual(mlp_times[0], "15:00")
        self.assertEqual(mlp_times[-1], "16:15")

    def test_compare_with_aligned_neighbor_flows(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        aligned_neighbors = [round(p["flow"] * 1.12 + 40.0, 1) for p in history]
        status, body, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 102,
                "horizon_steps": 8,
                "history": history,
                "neighbor_flows": aligned_neighbors,
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(body["station_id"], 102)
        self._assert_series_valid(body["mlp_nn"]["predicted_series"], 8)
        self._assert_metrics_valid(body["mlp_nn"]["metrics"])
        self._assert_series_valid(body["ewma"]["predicted_series"], 8)
        self._assert_metrics_valid(body["ewma"]["metrics"])

    def test_compare_with_short_list_neighbor_flows(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        status_high, body_high, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 103,
                "horizon_steps": 6,
                "history": history,
                "neighbor_flows": [1850.0, 2050.0, 1920.0],
            },
        )
        status_low, body_low, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 103,
                "horizon_steps": 6,
                "history": history,
                "neighbor_flows": [300.0, 350.0, 320.0],
            },
        )
        self.assertEqual(status_high, 200)
        self.assertEqual(status_low, 200)
        self._assert_series_valid(body_high["mlp_nn"]["predicted_series"], 6)
        self._assert_metrics_valid(body_high["mlp_nn"]["metrics"])
        self._assert_series_valid(body_low["mlp_nn"]["predicted_series"], 6)
        self._assert_metrics_valid(body_low["mlp_nn"]["metrics"])

        avg_high = sum(p["flow"] for p in body_high["mlp_nn"]["predicted_series"]) / 6.0
        avg_low = sum(p["flow"] for p in body_low["mlp_nn"]["predicted_series"]) / 6.0
        self.assertGreater(avg_high, avg_low)

    def test_compare_short_history_fallback(self) -> None:
        history = _make_history(count=10, step_minutes=10)
        status, body, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 104,
                "horizon_steps": 4,
                "history": history,
                "neighbor_flows": [1000.0, 1100.0, 950.0],
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(body["station_id"], 104)
        self._assert_series_valid(body["mlp_nn"]["predicted_series"], 4)
        self._assert_metrics_valid(body["mlp_nn"]["metrics"])
        self._assert_series_valid(body["ewma"]["predicted_series"], 4)
        self._assert_metrics_valid(body["ewma"]["metrics"])
        # 10-min step delta preserved
        self.assertEqual(body["mlp_nn"]["predicted_series"][0]["time"], "07:40")
        self.assertEqual(body["mlp_nn"]["predicted_series"][1]["time"], "07:50")

    def test_compare_validation_error_short_history(self) -> None:
        for endpoint in ("/predict/short-term", "/predict/compare"):
            status, body, _ = _asgi_request(
                "POST",
                endpoint,
                {
                    "station_id": 105,
                    "horizon_steps": 6,
                    "history": [{"time": "2026-12-20 08:00:00", "flow": 800}],
                },
            )
            self.assertEqual(status, 400, f"{endpoint} expected 400, got {status}: {body}")

        status_empty, _, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 105,
                "horizon_steps": 6,
                "history": [],
            },
        )
        self.assertEqual(status_empty, 400)

    def test_compare_fallback_15min_delta_and_constant_series(self) -> None:
        # Non-positive delta between last two points should fall back to 15 minutes
        history = [
            {"time": "2026-12-20 08:00:00", "flow": 600.0},
            {"time": "2026-12-20 08:15:00", "flow": 600.0},
            {"time": "2026-12-20 08:15:00", "flow": 600.0},
        ]
        status, body, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 106,
                "horizon_steps": 3,
                "history": history,
            },
        )
        self.assertEqual(status, 200)
        times = [p["time"] for p in body["mlp_nn"]["predicted_series"]]
        self.assertEqual(times, ["08:30", "08:45", "09:00"])
        self._assert_metrics_valid(body["mlp_nn"]["metrics"])
        self._assert_metrics_valid(body["ewma"]["metrics"])

    def test_trace_id_passthrough_and_logging(self) -> None:
        trace_id = "trace_AbC-0123456789"
        with self.assertLogs("utfp.predict", level="INFO") as captured:
            status, body, resp_headers = _asgi_request(
                "GET",
                "/health",
                headers={"X-Trace-Id": trace_id},
            )
        self.assertEqual(status, 200)
        self.assertEqual(body.get("status"), "UP")
        self.assertEqual(resp_headers.get("x-trace-id"), trace_id)
        joined_logs = "\n".join(captured.output)
        self.assertIn(f"[trace={trace_id}]", joined_logs)
        self.assertIn("method=GET", joined_logs)
        self.assertIn("path=/health", joined_logs)
        self.assertIn("status=200", joined_logs)
        self.assertIn("elapsed_ms=", joined_logs)

    def test_trace_id_sanitizes_crlf_and_illegal_chars(self) -> None:
        invalid_values = [
            "abc123\r\nFAKE_INJECTED_LOG",
            "abc123\n",
            "invalid trace!@#",
            "a" * 65,
            "",
        ]
        for bad_trace_id in invalid_values:
            with self.assertLogs("utfp.predict", level="INFO") as captured:
                status, _, resp_headers = _asgi_request(
                    "GET",
                    "/health",
                    headers={"X-Trace-Id": bad_trace_id},
                )
            self.assertEqual(status, 200)
            actual_trace_id = resp_headers.get("x-trace-id", "")
            self.assertRegex(actual_trace_id, HEX_16_RE)
            self.assertNotEqual(actual_trace_id, bad_trace_id)
            joined_logs = "\n".join(captured.output)
            self.assertIn(f"[trace={actual_trace_id}]", joined_logs)
            self.assertNotIn("FAKE_INJECTED_LOG", joined_logs)
            for record in captured.records:
                msg = record.getMessage()
                self.assertNotIn("\r", msg)
                self.assertNotIn("\n", msg)

    def test_trace_id_generated_when_missing(self) -> None:
        with self.assertLogs("utfp.predict", level="INFO") as captured1:
            status1, _, resp_headers1 = _asgi_request("GET", "/health")
        with self.assertLogs("utfp.predict", level="INFO") as captured2:
            status2, _, resp_headers2 = _asgi_request("GET", "/health")
        self.assertEqual(status1, 200)
        self.assertEqual(status2, 200)
        trace_id1 = resp_headers1.get("x-trace-id", "")
        trace_id2 = resp_headers2.get("x-trace-id", "")
        self.assertRegex(trace_id1, HEX_16_RE)
        self.assertRegex(trace_id2, HEX_16_RE)
        self.assertNotEqual(trace_id1, trace_id2)
        self.assertIn(f"[trace={trace_id1}]", "\n".join(captured1.output))
        self.assertIn(f"[trace={trace_id2}]", "\n".join(captured2.output))



    def test_short_term_st_gru_onnx_inference(self) -> None:
        history = _make_history(count=48, step_minutes=15)
        for pt in history:
            pt["speed"] = 32.5
            pt["occupancy"] = 48.0
        status, body, _ = _asgi_request(
            "POST",
            "/predict/short-term",
            {
                "station_id": 2,
                "model_name": "ST_GRU",
                "horizon_steps": 8,
                "history": history,
                "neighbor_flows": [1100.0, 1180.0],
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(body["station_id"], 2)
        self.assertEqual(body["model_used"], "ST_GRU")
        self._assert_series_valid(body["predicted_series"], 8)
        self._assert_metrics_valid(body["metrics"])
        self.assertLess(body["elapsed_ms"], 1000)

    def test_short_term_st_gru_short_history_reports_actual_fallback(self) -> None:
        history = _make_history(count=20, step_minutes=15)
        status, body, _ = _asgi_request(
            "POST",
            "/predict/short-term",
            {"station_id": 4, "model_name": "ST_GRU", "horizon_steps": 6, "history": history},
        )
        self.assertEqual(status, 200)
        # 不足 24 步输入窗口时降级为 EWMA，必须如实上报，不能冒充 ST_GRU
        self.assertEqual(body["model_used"], "EWMA")
        self._assert_series_valid(body["predicted_series"], 6)

    def test_short_term_st_gru_treats_zero_speed_occupancy_as_missing(self) -> None:
        base_history = _make_history(count=48, step_minutes=15)
        zero_history = [dict(pt, speed=0.0, occupancy=0.0) for pt in base_history]

        def _run(history: List[Dict[str, Any]]) -> Dict[str, Any]:
            status, body, _ = _asgi_request(
                "POST",
                "/predict/short-term",
                {"station_id": 5, "model_name": "ST_GRU", "horizon_steps": 6, "history": history},
            )
            self.assertEqual(status, 200)
            return body

        plain = _run(base_history)
        zeroed = _run(zero_history)
        # 库表默认 0.00 代表"未采集"，结果应与不传 speed/occupancy 完全一致
        self.assertEqual(plain["predicted_series"], zeroed["predicted_series"])
        self.assertEqual(plain["metrics"], zeroed["metrics"])

    def test_history_point_accepts_out_of_range_occupancy(self) -> None:
        history = [dict(pt, speed=30.0, occupancy=180.0) for pt in _make_history(count=36)]
        status, body, _ = _asgi_request(
            "POST",
            "/predict/compare",
            {"station_id": 6, "horizon_steps": 6, "history": history},
        )
        # 个别脏数据不能让整批对比请求 422 而被后端静默降级
        self.assertEqual(status, 200)
        self._assert_series_valid(body["mlp_nn"]["predicted_series"], 6)

    def test_compare_models_three_tier_aligned(self) -> None:
        history = _make_history(count=48, step_minutes=15)
        status, body, _ = _asgi_request(
            "POST",
            "/predict/compare-models",
            {
                "station_id": 3,
                "horizon_steps": 6,
                "history": history,
                "neighbor_flows": [950.0, 1020.0],
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(
            set(body.keys()),
            {"station_id", "st_gru", "st_gru_model_used", "mlp_nn", "ewma", "dl_model_ready", "elapsed_ms"},
        )
        self.assertTrue(body["dl_model_ready"])
        self.assertEqual(body["st_gru_model_used"], "ST_GRU")
        for key in ("st_gru", "mlp_nn", "ewma"):
            self._assert_series_valid(body[key]["predicted_series"], 6)
            self._assert_metrics_valid(body[key]["metrics"])
        self.assertEqual(
            [p["time"] for p in body["st_gru"]["predicted_series"]],
            [p["time"] for p in body["ewma"]["predicted_series"]],
        )

    def test_health_and_models_info_report_dl_ready(self) -> None:
        status_h, body_h, _ = _asgi_request("GET", "/health")
        self.assertEqual(status_h, 200)
        self.assertTrue(body_h.get("dl_model_ready"))

        status_m, body_m, _ = _asgi_request("GET", "/models/info")
        self.assertEqual(status_m, 200)
        self.assertTrue(body_m.get("dl_model_ready"))
        self.assertIn("ST_GRU", body_m.get("supported_models", []))


class MlpCacheTest(unittest.TestCase):
    def setUp(self) -> None:
        configure_mlp_cache(
            maxsize=DEFAULT_MLP_CACHE_MAXSIZE,
            ttl_seconds=DEFAULT_MLP_CACHE_TTL_SEC,
        )
        clear_mlp_cache()

    def tearDown(self) -> None:
        configure_mlp_cache(
            maxsize=DEFAULT_MLP_CACHE_MAXSIZE,
            ttl_seconds=DEFAULT_MLP_CACHE_TTL_SEC,
        )
        clear_mlp_cache()

    @staticmethod
    def _make_series(count: int = 36) -> Tuple[List[datetime], List[float]]:
        history = _make_history(count=count, step_minutes=15)
        timestamps = [datetime.strptime(p["time"], "%Y-%m-%d %H:%M:%S") for p in history]
        flows = [float(p["flow"]) for p in history]
        return timestamps, flows

    def test_mlp_cache_hit_skips_refit_and_isolates_copies(self) -> None:
        timestamps, flows = self._make_series(36)
        orig_fit = MLPRegressor.fit
        fit_calls = 0

        def _counting_fit(model_self: MLPRegressor, *args: Any, **kwargs: Any) -> Any:
            nonlocal fit_calls
            fit_calls += 1
            return orig_fit(model_self, *args, **kwargs)

        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls, \
             mock.patch.object(MLPRegressor, "fit", autospec=True, side_effect=_counting_fit):
            preds1, metrics1 = predict_neural_network(
                timestamps, flows, horizon_steps=6, eval_steps=6, station_id=10
            )
            first_fit_calls = fit_calls
            self.assertEqual(mock_mlp_cls.call_count, 1)
            self.assertGreaterEqual(first_fit_calls, 1)

            preds2, metrics2 = predict_neural_network(
                timestamps, flows, horizon_steps=6, eval_steps=6, station_id=10
            )
            self.assertEqual(mock_mlp_cls.call_count, 1)
            self.assertEqual(fit_calls, first_fit_calls)
            self.assertEqual(preds1, preds2)
            self.assertEqual(metrics1, metrics2)
            self.assertIsNot(preds1, preds2)
            self.assertIsNot(metrics1, metrics2)

            # Mutating returned containers must not pollute cached entry
            preds1[0] = -999
            preds1.append(12345)
            metrics1["mae"] = 999999.0
            metrics1["injected"] = 1.0

            preds3, metrics3 = predict_neural_network(
                timestamps, flows, horizon_steps=6, eval_steps=6, station_id=10
            )
            self.assertEqual(mock_mlp_cls.call_count, 1)
            self.assertEqual(fit_calls, first_fit_calls)
            self.assertEqual(preds3, preds2)
            self.assertEqual(metrics3, metrics2)
            self.assertNotIn("injected", metrics3)

        stats = get_mlp_cache_stats()
        self.assertEqual(stats["size"], 1)
        self.assertEqual(stats["hits"], 2)
        self.assertEqual(stats["misses"], 1)

    def test_mlp_cache_key_isolation_across_parameters_and_series(self) -> None:
        timestamps, flows = self._make_series(36)
        altered_flows = list(flows)
        # Same length and same first/last timestamps & endpoints, only an interior flow changes
        altered_flows[len(altered_flows) // 2] += 42.5

        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            # 1. Baseline
            predict_neural_network(timestamps, flows, horizon_steps=6, eval_steps=6, station_id=1)
            # 2-3. Different station_id
            predict_neural_network(timestamps, flows, horizon_steps=6, eval_steps=6, station_id=2)
            predict_neural_network(timestamps, flows, horizon_steps=6, eval_steps=6, station_id=None)
            # 4. Different horizon_steps
            predict_neural_network(timestamps, flows, horizon_steps=8, eval_steps=6, station_id=1)
            # 5-6. Different eval_steps
            predict_neural_network(timestamps, flows, horizon_steps=6, eval_steps=8, station_id=1)
            predict_neural_network(timestamps, flows, horizon_steps=6, eval_steps=None, station_id=1)
            # 7. Altered historical flow value (same length & last timestamp)
            predict_neural_network(timestamps, altered_flows, horizon_steps=6, eval_steps=6, station_id=1)
            # 8-9. Different neighbor_flows
            predict_neural_network(
                timestamps, flows, horizon_steps=6, eval_steps=6, station_id=1, neighbor_flows=[1000.0, 1100.0]
            )
            predict_neural_network(
                timestamps, flows, horizon_steps=6, eval_steps=6, station_id=1, neighbor_flows=[1000.0, 1250.0]
            )
            self.assertEqual(mock_mlp_cls.call_count, 9)

            # Repeating baseline must hit cache
            predict_neural_network(timestamps, flows, horizon_steps=6, eval_steps=6, station_id=1)
            self.assertEqual(mock_mlp_cls.call_count, 9)

        stats = get_mlp_cache_stats()
        self.assertEqual(stats["size"], 9)
        self.assertEqual(stats["misses"], 9)
        self.assertEqual(stats["hits"], 1)

    def test_mlp_cache_ttl_expiration_triggers_refit(self) -> None:
        configure_mlp_cache(maxsize=32, ttl_seconds=10.0)
        timestamps, flows = self._make_series(36)
        clock = {"now": 1000.0}

        with mock.patch("models.mlp_nn_model.time.monotonic", side_effect=lambda: clock["now"]), \
             mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            res1 = predict_neural_network(timestamps, flows, horizon_steps=6, station_id=20)
            self.assertEqual(mock_mlp_cls.call_count, 1)

            clock["now"] = 1009.9
            res2 = predict_neural_network(timestamps, flows, horizon_steps=6, station_id=20)
            self.assertEqual(mock_mlp_cls.call_count, 1)
            self.assertEqual(res1, res2)

            # Advance to TTL boundary -> expired, must refit
            clock["now"] = 1010.0
            res3 = predict_neural_network(timestamps, flows, horizon_steps=6, station_id=20)
            self.assertEqual(mock_mlp_cls.call_count, 2)
            self.assertEqual(res1, res3)

            # Subsequent call within new TTL hits refreshed entry
            clock["now"] = 1015.0
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=20)
            self.assertEqual(mock_mlp_cls.call_count, 2)

        stats = get_mlp_cache_stats()
        self.assertEqual(stats["expirations"], 1)
        self.assertEqual(stats["size"], 1)
        self.assertEqual(stats["hits"], 2)
        self.assertEqual(stats["misses"], 2)

    def test_mlp_cache_lru_bounded_eviction(self) -> None:
        configure_mlp_cache(maxsize=2, ttl_seconds=60.0)
        timestamps, flows = self._make_series(36)

        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            # Fill [A(1), B(2)]
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=1)
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=2)
            self.assertEqual(mock_mlp_cls.call_count, 2)
            self.assertEqual(get_mlp_cache_stats()["size"], 2)

            # Access A(1) to promote it to MRU -> order becomes [B(2), A(1)]
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=1)
            self.assertEqual(mock_mlp_cls.call_count, 2)

            # Insert C(3) -> evicts LRU B(2), cache holds [A(1), C(3)]
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=3)
            self.assertEqual(mock_mlp_cls.call_count, 3)
            stats = get_mlp_cache_stats()
            self.assertEqual(stats["size"], 2)
            self.assertEqual(stats["evictions"], 1)

            # A(1) and C(3) remain cached
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=1)
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=3)
            self.assertEqual(mock_mlp_cls.call_count, 3)

            # B(2) was evicted and must refit, keeping size strictly bounded at 2
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=2)
            self.assertEqual(mock_mlp_cls.call_count, 4)
            stats = get_mlp_cache_stats()
            self.assertEqual(stats["size"], 2)
            self.assertEqual(stats["evictions"], 2)

    def test_mlp_cache_disabled_and_error_fallback_not_cached(self) -> None:
        timestamps, flows = self._make_series(36)

        # Disabled via maxsize=0
        configure_mlp_cache(maxsize=0, ttl_seconds=60.0)
        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=30)
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=30)
            self.assertEqual(mock_mlp_cls.call_count, 2)
            stats = get_mlp_cache_stats()
            self.assertFalse(stats["enabled"])
            self.assertEqual(stats["size"], 0)

        # Disabled via ttl_seconds=0
        configure_mlp_cache(maxsize=16, ttl_seconds=0.0)
        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=30)
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=30)
            self.assertEqual(mock_mlp_cls.call_count, 2)
            self.assertFalse(get_mlp_cache_stats()["enabled"])

        # Fit failure falls back to EWMA without populating cache
        configure_mlp_cache(maxsize=16, ttl_seconds=60.0)
        clear_mlp_cache()
        with mock.patch.object(MLPRegressor, "fit", side_effect=RuntimeError("boom")):
            fallback_preds, fallback_metrics = predict_neural_network(
                timestamps, flows, horizon_steps=6, station_id=31
            )
            self.assertEqual(len(fallback_preds), 6)
            self.assertIn("mae", fallback_metrics)
            self.assertEqual(get_mlp_cache_stats()["size"], 0)

        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            predict_neural_network(timestamps, flows, horizon_steps=6, station_id=31)
            self.assertEqual(mock_mlp_cls.call_count, 1)
            self.assertEqual(get_mlp_cache_stats()["size"], 1)

    def test_http_endpoints_pass_station_id_and_hit_mlp_cache(self) -> None:
        history = _make_history(count=36, step_minutes=15)

        with mock.patch("models.mlp_nn_model.MLPRegressor", wraps=MLPRegressor) as mock_mlp_cls:
            s1, b1, _ = _asgi_request(
                "POST",
                "/predict/short-term",
                {"station_id": 77, "model_name": "MLP_NN", "horizon_steps": 6, "history": history},
            )
            s2, b2, _ = _asgi_request(
                "POST",
                "/predict/short-term",
                {"station_id": 77, "model_name": "MLP_NN", "horizon_steps": 6, "history": history},
            )
            self.assertEqual(s1, 200)
            self.assertEqual(s2, 200)
            self.assertEqual(b1["predicted_series"], b2["predicted_series"])
            self.assertEqual(b1["metrics"], b2["metrics"])
            self.assertEqual(mock_mlp_cls.call_count, 1)

            # Different station_id must not collide with station 77
            s3, _, _ = _asgi_request(
                "POST",
                "/predict/short-term",
                {"station_id": 78, "model_name": "MLP_NN", "horizon_steps": 6, "history": history},
            )
            self.assertEqual(s3, 200)
            self.assertEqual(mock_mlp_cls.call_count, 2)

            # /predict/compare and /predict/compare-models share aligned eval_steps & station_id cache key
            s4, b4, _ = _asgi_request(
                "POST",
                "/predict/compare",
                {"station_id": 88, "horizon_steps": 6, "history": history},
            )
            s5, b5, _ = _asgi_request(
                "POST",
                "/predict/compare-models",
                {"station_id": 88, "horizon_steps": 6, "history": history},
            )
            self.assertEqual(s4, 200)
            self.assertEqual(s5, 200)
            self.assertEqual(b4["mlp_nn"], b5["mlp_nn"])
            self.assertEqual(mock_mlp_cls.call_count, 3)


if __name__ == "__main__":
    unittest.main(verbosity=2)
