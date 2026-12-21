import asyncio
import json
import math
import os
import re
import sys
import unittest
from datetime import datetime, timedelta
from typing import Any, Dict, List, Optional, Tuple

SERVICE_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if SERVICE_ROOT not in sys.path:
    sys.path.insert(0, SERVICE_ROOT)

from main import app  # noqa: E402

HH_MM_RE = re.compile(r"^\d{2}:\d{2}$")


def _asgi_request(
    method: str,
    path: str,
    json_body: Optional[Dict[str, Any]] = None,
) -> Tuple[int, Dict[str, Any]]:
    """Invoke the FastAPI ASGI app directly without requiring httpx or pytest."""
    body_bytes = b""
    headers = [(b"host", b"testserver")]
    if json_body is not None:
        body_bytes = json.dumps(json_body).encode("utf-8")
        headers.append((b"content-type", b"application/json"))
        headers.append((b"content-length", str(len(body_bytes)).encode("ascii")))

    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": method.upper(),
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("ascii"),
        "query_string": b"",
        "headers": headers,
        "client": ("127.0.0.1", 12345),
        "server": ("testserver", 80),
    }

    sent = False
    status_code = 500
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
        elif message["type"] == "http.response.body":
            chunk = message.get("body", b"")
            if chunk:
                response_chunks.append(chunk)

    asyncio.run(app(scope, receive, send))
    raw_text = b"".join(response_chunks).decode("utf-8")
    payload = json.loads(raw_text) if raw_text else {}
    return status_code, payload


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
        status, body = _asgi_request("GET", "/health")
        self.assertEqual(status, 200)
        self.assertEqual(body.get("status"), "UP")
        self.assertEqual(body.get("service"), "utfp-predict-service")

    def test_short_term_mlp_nn_and_ewma(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        for model_name in ("MLP_NN", "EWMA"):
            status, body = _asgi_request(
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

    def test_compare_without_neighbor_flows(self) -> None:
        history = _make_history(count=36, step_minutes=15)
        status, body = _asgi_request(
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
        status, body = _asgi_request(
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
        status_high, body_high = _asgi_request(
            "POST",
            "/predict/compare",
            {
                "station_id": 103,
                "horizon_steps": 6,
                "history": history,
                "neighbor_flows": [1850.0, 2050.0, 1920.0],
            },
        )
        status_low, body_low = _asgi_request(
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
        status, body = _asgi_request(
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
            status, body = _asgi_request(
                "POST",
                endpoint,
                {
                    "station_id": 105,
                    "horizon_steps": 6,
                    "history": [{"time": "2026-12-20 08:00:00", "flow": 800}],
                },
            )
            self.assertEqual(status, 400, f"{endpoint} expected 400, got {status}: {body}")

        status_empty, _ = _asgi_request(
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
        status, body = _asgi_request(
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


if __name__ == "__main__":
    unittest.main(verbosity=2)
