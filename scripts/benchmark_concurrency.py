#!/usr/bin/env python3
"""
UTFP High-Concurrency Benchmark & Verification Suite (v1.6)

Zero-dependency Python 3 stdlib script supporting:
  --mode baseline : Pre-optimization baseline benchmark -> docs/benchmark_baseline.json
  --mode full     : Post-optimization full 4-scenario benchmark & assertions
                    -> docs/benchmark_v1.6_report.md (+ optional JSON)

Usage:
  python scripts/benchmark_concurrency.py --mode baseline
  python scripts/benchmark_concurrency.py --mode full
"""

import argparse
import concurrent.futures
import datetime
import json
import math
import os
import statistics
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_BASE_URL = "http://127.0.0.1:8080"
BENCH_STATION_CODE = "BENCH-TMP"
SCRIPT_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = SCRIPT_DIR.parent
DEFAULT_BASELINE_JSON = PROJECT_ROOT / "docs" / "benchmark_baseline.json"
DEFAULT_REPORT_MD = PROJECT_ROOT / "docs" / "benchmark_v1.6_report.md"


def percentile(sorted_values: List[float], p: float) -> float:
    if not sorted_values:
        return 0.0
    if len(sorted_values) == 1:
        return round(sorted_values[0], 2)
    k = (len(sorted_values) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return round(sorted_values[int(k)], 2)
    val = sorted_values[f] + (sorted_values[c] - sorted_values[f]) * (k - f)
    return round(val, 2)


def summarize_latencies(latencies_ms: List[float], wall_time_s: float) -> Dict[str, Any]:
    if not latencies_ms:
        return {
            "count": 0,
            "wallTimeMs": round(wall_time_s * 1000.0, 2),
            "qps": 0.0,
            "minMs": 0.0,
            "avgMs": 0.0,
            "p50Ms": 0.0,
            "p95Ms": 0.0,
            "p99Ms": 0.0,
            "maxMs": 0.0,
        }
    s = sorted(latencies_ms)
    qps = len(s) / wall_time_s if wall_time_s > 0 else 0.0
    return {
        "count": len(s),
        "wallTimeMs": round(wall_time_s * 1000.0, 2),
        "qps": round(qps, 2),
        "minMs": round(s[0], 2),
        "avgMs": round(statistics.mean(s), 2),
        "p50Ms": percentile(s, 50),
        "p95Ms": percentile(s, 95),
        "p99Ms": percentile(s, 99),
        "maxMs": round(s[-1], 2),
    }


def http_request(
    base_url: str,
    method: str,
    path: str,
    token: Optional[str] = None,
    json_body: Optional[Any] = None,
    extra_headers: Optional[Dict[str, str]] = None,
    timeout: float = 60.0,
) -> Tuple[int, Dict[str, str], Optional[Any], float, Optional[str]]:
    """
    Execute an HTTP request using urllib.request.
    Returns: (http_status, lowercased_headers, parsed_json_or_none, elapsed_ms, error_str)
    """
    url = base_url.rstrip("/") + path
    headers: Dict[str, str] = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data: Optional[bytes] = None
    if json_body is not None:
        data = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    if extra_headers:
        headers.update(extra_headers)

    req = urllib.request.Request(url=url, data=data, headers=headers, method=method.upper())
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            elapsed_ms = (time.perf_counter() - t0) * 1000.0
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
            parsed = None
            if raw:
                try:
                    parsed = json.loads(raw.decode("utf-8"))
                except Exception:
                    parsed = raw.decode("utf-8", errors="replace")
            return resp.status, resp_headers, parsed, elapsed_ms, None
    except urllib.error.HTTPError as e:
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        resp_headers = {k.lower(): v for k, v in e.headers.items()} if e.headers else {}
        raw = b""
        try:
            raw = e.read()
        except Exception:
            pass
        parsed = None
        if raw:
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except Exception:
                parsed = raw.decode("utf-8", errors="replace")
        return e.code, resp_headers, parsed, elapsed_ms, None
    except Exception as ex:
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return 0, {}, None, elapsed_ms, str(ex)


def wait_for_health(base_url: str, timeout_s: float = 30.0) -> Dict[str, Any]:
    deadline = time.time() + timeout_s
    last_err = None
    while time.time() < deadline:
        status, _, body, _, err = http_request(base_url, "GET", "/api/v1/health", timeout=5.0)
        if status == 200 and isinstance(body, dict) and body.get("code") == 200:
            return body.get("data", {})
        last_err = err or f"HTTP {status}"
        time.sleep(0.5)
    raise RuntimeError(f"Backend health check failed after {timeout_s}s: {last_err}")


def login_admin(base_url: str, username: str, password: str) -> str:
    status, _, body, _, err = http_request(
        base_url,
        "POST",
        "/api/v1/auth/login",
        json_body={"username": username, "password": password},
        timeout=15.0,
    )
    if err or status != 200 or not isinstance(body, dict) or body.get("code") != 200:
        raise RuntimeError(f"Admin login failed: status={status}, err={err}")
    token = (body.get("data") or {}).get("token")
    if not token:
        raise RuntimeError("Admin login returned empty token")
    return token


def get_middleware_status(base_url: str, token: str) -> Dict[str, Any]:
    status, _, body, _, err = http_request(base_url, "GET", "/api/v1/system/middleware-status", token=token)
    if err or status != 200 or not isinstance(body, dict):
        return {}
    return body.get("data") or {}


def get_dashboard_summary(base_url: str, token: str) -> Dict[str, Any]:
    status, _, body, _, err = http_request(base_url, "GET", "/api/v1/dashboard/summary", token=token)
    if err or status != 200 or not isinstance(body, dict):
        return {}
    return body.get("data") or {}


def list_stations(base_url: str, token: str, keyword: Optional[str] = None) -> List[Dict[str, Any]]:
    path = "/api/v1/stations"
    if keyword:
        path += "?keyword=" + urllib.parse.quote(keyword)
    status, _, body, _, err = http_request(base_url, "GET", path, token=token)
    if err or status != 200 or not isinstance(body, dict):
        raise RuntimeError(f"Failed to list stations: status={status}, err={err}")
    data = body.get("data")
    if isinstance(data, list):
        return data
    if isinstance(data, dict) and isinstance(data.get("records"), list):
        return data["records"]
    return []


def count_all_station_records(base_url: str, token: str, stations: List[Dict[str, Any]]) -> int:
    total = 0
    for st in stations:
        st_id = st.get("id")
        if st_id is None:
            continue
        status, _, body, _, err = http_request(
            base_url, "GET", f"/api/v1/stations/{st_id}/history?limit=288", token=token
        )
        if not err and status == 200 and isinstance(body, dict) and isinstance(body.get("data"), list):
            total += len(body["data"])
    return total


def cleanup_existing_bench_stations(base_url: str, token: str) -> int:
    removed = 0
    stations = list_stations(base_url, token, keyword=BENCH_STATION_CODE)
    for st in stations:
        if st.get("stationCode") == BENCH_STATION_CODE and st.get("id") is not None:
            st_id = st["id"]
            status, _, _, _, err = http_request(base_url, "DELETE", f"/api/v1/stations/{st_id}", token=token)
            if not err and status == 200:
                removed += 1
    return removed


def create_bench_station(base_url: str, token: str) -> Dict[str, Any]:
    payload = {
        "stationCode": BENCH_STATION_CODE,
        "stationName": "压测临时卡口-BENCH-TMP",
        "district": "压测临时区",
        "longitude": 117.000000,
        "latitude": 36.650000,
        "flowThreshold": 1200,
        "speedThreshold": 25.0,
        "status": 1,
    }
    status, _, body, _, err = http_request(base_url, "POST", "/api/v1/stations", token=token, json_body=payload)
    if err or status != 200 or not isinstance(body, dict) or body.get("code") != 200:
        raise RuntimeError(f"Failed to create BENCH-TMP station: status={status}, body={body}, err={err}")
    return body["data"]


def trigger_cache_eviction(base_url: str, token: str, station_id: int, flow_threshold: int) -> None:
    status, _, body, _, err = http_request(
        base_url,
        "PUT",
        f"/api/v1/stations/{station_id}",
        token=token,
        json_body={"flowThreshold": flow_threshold},
    )
    if err or status != 200 or not isinstance(body, dict) or body.get("code") != 200:
        raise RuntimeError(f"Failed to update BENCH-TMP to evict cache: status={status}, body={body}, err={err}")


def delete_bench_station(base_url: str, token: str, station_id: int) -> bool:
    status, _, body, _, err = http_request(base_url, "DELETE", f"/api/v1/stations/{station_id}", token=token)
    return (not err) and status == 200 and isinstance(body, dict) and body.get("code") == 200


def warmup_jvm(base_url: str, token: str, count: int = 20) -> Dict[str, Any]:
    latencies: List[float] = []
    errors = 0
    t0 = time.perf_counter()
    for _ in range(count):
        status, _, body, elapsed_ms, err = http_request(
            base_url, "GET", "/api/v1/dashboard/summary", token=token, timeout=30.0
        )
        latencies.append(elapsed_ms)
        if err or status != 200 or not isinstance(body, dict) or body.get("code") != 200:
            errors += 1
    wall_s = time.perf_counter() - t0
    stats = summarize_latencies(latencies, wall_s)
    stats["errors"] = errors
    return stats


def extract_cache_metrics(mw_status: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    cm = mw_status.get("cacheMetrics")
    if isinstance(cm, dict):
        return cm
    return None


def compute_cache_delta(before: Optional[Dict[str, Any]], after: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    if not before or not after:
        return None
    delta: Dict[str, Any] = {}
    for key in ("hits", "misses", "dbLoads", "singleFlightCoalesced"):
        if key in before and key in after:
            delta[key] = after[key] - before[key]
    if "hitRate" in after:
        delta["hitRateAfter"] = after["hitRate"]
    return delta


def run_dashboard_cold_read(
    base_url: str,
    token: str,
    station_id: int,
    concurrency: int = 100,
) -> Dict[str, Any]:
    # Evict dashboard cache right before cold read
    trigger_cache_eviction(base_url, token, station_id, 1201)
    mw_before = get_middleware_status(base_url, token)
    cm_before = extract_cache_metrics(mw_before)

    barrier = threading.Barrier(concurrency)
    start_times: List[float] = []
    start_lock = threading.Lock()

    def worker() -> Tuple[int, Optional[int], float, Optional[str]]:
        barrier.wait()
        with start_lock:
            if not start_times:
                start_times.append(time.perf_counter())
        status, _, body, elapsed_ms, err = http_request(
            base_url, "GET", "/api/v1/dashboard/summary", token=token, timeout=60.0
        )
        api_code = body.get("code") if isinstance(body, dict) else None
        return status, api_code, elapsed_ms, err

    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(worker) for _ in range(concurrency)]
        results = [f.result() for f in futures]
    end_ts = time.perf_counter()
    wall_s = end_ts - (start_times[0] if start_times else end_ts)

    mw_after = get_middleware_status(base_url, token)
    cm_after = extract_cache_metrics(mw_after)

    latencies: List[float] = []
    status_counts: Dict[str, int] = {}
    api_codes: Dict[str, int] = {}
    errors: List[str] = []
    success = 0
    for status, api_code, elapsed_ms, err in results:
        latencies.append(elapsed_ms)
        sk = str(status)
        status_counts[sk] = status_counts.get(sk, 0) + 1
        if api_code is not None:
            ak = str(api_code)
            api_codes[ak] = api_codes.get(ak, 0) + 1
        if err:
            errors.append(err)
        elif status == 200 and api_code == 200:
            success += 1

    res = summarize_latencies(latencies, wall_s)
    res.update(
        {
            "concurrency": concurrency,
            "totalRequests": concurrency,
            "successCount": success,
            "errorCount": concurrency - success,
            "httpStatusCodes": status_counts,
            "apiCodes": api_codes,
            "cacheMetricsBefore": cm_before,
            "cacheMetricsAfter": cm_after,
            "cacheMetricsDelta": compute_cache_delta(cm_before, cm_after),
        }
    )
    if errors:
        res["sampleErrors"] = errors[:5]
    return res


def run_dashboard_warm_read(
    base_url: str,
    token: str,
    concurrency: int = 100,
    requests_per_worker: int = 5,
) -> Dict[str, Any]:
    # Ensure cache is populated
    get_dashboard_summary(base_url, token)
    mw_before = get_middleware_status(base_url, token)
    cm_before = extract_cache_metrics(mw_before)

    barrier = threading.Barrier(concurrency)
    start_times: List[float] = []
    start_lock = threading.Lock()

    def worker() -> List[Tuple[int, Optional[int], float, Optional[str]]]:
        barrier.wait()
        with start_lock:
            if not start_times:
                start_times.append(time.perf_counter())
        out: List[Tuple[int, Optional[int], float, Optional[str]]] = []
        for _ in range(requests_per_worker):
            status, _, body, elapsed_ms, err = http_request(
                base_url, "GET", "/api/v1/dashboard/summary", token=token, timeout=60.0
            )
            api_code = body.get("code") if isinstance(body, dict) else None
            out.append((status, api_code, elapsed_ms, err))
        return out

    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(worker) for _ in range(concurrency)]
        all_results: List[Tuple[int, Optional[int], float, Optional[str]]] = []
        for f in futures:
            all_results.extend(f.result())
    end_ts = time.perf_counter()
    wall_s = end_ts - (start_times[0] if start_times else end_ts)

    mw_after = get_middleware_status(base_url, token)
    cm_after = extract_cache_metrics(mw_after)

    latencies: List[float] = []
    status_counts: Dict[str, int] = {}
    api_codes: Dict[str, int] = {}
    errors: List[str] = []
    success = 0
    for status, api_code, elapsed_ms, err in all_results:
        latencies.append(elapsed_ms)
        sk = str(status)
        status_counts[sk] = status_counts.get(sk, 0) + 1
        if api_code is not None:
            ak = str(api_code)
            api_codes[ak] = api_codes.get(ak, 0) + 1
        if err:
            errors.append(err)
        elif status == 200 and api_code == 200:
            success += 1

    total_reqs = concurrency * requests_per_worker
    res = summarize_latencies(latencies, wall_s)
    res.update(
        {
            "concurrency": concurrency,
            "requestsPerWorker": requests_per_worker,
            "totalRequests": total_reqs,
            "successCount": success,
            "errorCount": total_reqs - success,
            "httpStatusCodes": status_counts,
            "apiCodes": api_codes,
            "cacheMetricsBefore": cm_before,
            "cacheMetricsAfter": cm_after,
            "cacheMetricsDelta": compute_cache_delta(cm_before, cm_after),
        }
    )
    if errors:
        res["sampleErrors"] = errors[:5]
    return res


def dispatch_bench_alert(
    base_url: str,
    token: str,
    station_id: int,
    extra_headers: Optional[Dict[str, str]] = None,
) -> Tuple[int, Optional[Any], float, Optional[str]]:
    payload = {
        "stationId": station_id,
        "peakFlow": 1800,
        "peakTime": "2026-12-21 18:00:00",
        "modelName": "BENCHMARK",
        "message": "压测临时工单-高并发乐观锁与幂等性验证",
        "forceCreate": True,
    }
    status, _, body, elapsed_ms, err = http_request(
        base_url,
        "POST",
        "/api/v1/alerts/dispatch",
        token=token,
        json_body=payload,
        extra_headers=extra_headers,
        timeout=30.0,
    )
    return status, body, elapsed_ms, err


def run_alert_optimistic_lock_test(
    base_url: str,
    token: str,
    station_id: int,
    concurrency: int = 20,
    include_version: bool = False,
) -> Dict[str, Any]:
    status, body, _, err = dispatch_bench_alert(base_url, token, station_id)
    if err or status != 200 or not isinstance(body, dict) or body.get("code") != 200:
        raise RuntimeError(f"Failed to dispatch bench alert: status={status}, body={body}, err={err}")
    alert_obj = (body.get("data") or {}).get("alert") or {}
    alert_id = alert_obj.get("id")
    if not alert_id:
        raise RuntimeError(f"Dispatched alert missing id: {body}")

    # Check enrichAlerts to verify version field visibility
    alert_version = alert_obj.get("version")
    enriched_has_version = False
    l_status, _, l_body, _, l_err = http_request(
        base_url, "GET", f"/api/v1/alerts?stationId={station_id}", token=token
    )
    if not l_err and l_status == 200 and isinstance(l_body, dict):
        items = l_body.get("data")
        if isinstance(items, list):
            for it in items:
                if it.get("id") == alert_id and "version" in it:
                    enriched_has_version = True
                    if alert_version is None:
                        alert_version = it.get("version")
                    break
    if alert_version is None:
        alert_version = 0

    barrier = threading.Barrier(concurrency)
    start_times: List[float] = []
    start_lock = threading.Lock()

    def worker(idx: int) -> Tuple[int, Optional[int], float, Optional[str]]:
        payload: Dict[str, Any] = {"handleNote": f"并发压测工单处置-worker-{idx}"}
        if include_version:
            payload["version"] = alert_version
        barrier.wait()
        with start_lock:
            if not start_times:
                start_times.append(time.perf_counter())
        st, _, resp_body, elapsed_ms, req_err = http_request(
            base_url,
            "PUT",
            f"/api/v1/alerts/{alert_id}/handle",
            token=token,
            json_body=payload,
            timeout=30.0,
        )
        api_code = resp_body.get("code") if isinstance(resp_body, dict) else None
        return st, api_code, elapsed_ms, req_err

    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(worker, i) for i in range(concurrency)]
        results = [f.result() for f in futures]
    end_ts = time.perf_counter()
    wall_s = end_ts - (start_times[0] if start_times else end_ts)

    latencies: List[float] = []
    http_counts: Dict[str, int] = {}
    api_counts: Dict[str, int] = {}
    errors: List[str] = []
    for st, api_code, elapsed_ms, req_err in results:
        latencies.append(elapsed_ms)
        http_counts[str(st)] = http_counts.get(str(st), 0) + 1
        if api_code is not None:
            api_counts[str(api_code)] = api_counts.get(str(api_code), 0) + 1
        if req_err:
            errors.append(req_err)

    ok_200 = http_counts.get("200", 0)
    conflict_409 = http_counts.get("409", 0)
    silent_overwrites = max(0, ok_200 - 1)

    res = summarize_latencies(latencies, wall_s)
    res.update(
        {
            "alertId": alert_id,
            "initialVersion": alert_version,
            "enrichedHasVersion": enriched_has_version,
            "concurrency": concurrency,
            "totalRequests": concurrency,
            "httpStatusCodes": http_counts,
            "apiCodes": api_counts,
            "success200Count": ok_200,
            "conflict409Count": conflict_409,
            "silentOverwriteCount": silent_overwrites,
        }
    )
    if errors:
        res["sampleErrors"] = errors[:5]
    return res


def run_idempotent_dedup_test(
    base_url: str,
    token: str,
    station_id: int,
    concurrency: int = 10,
) -> Dict[str, Any]:
    idem_key = f"bench-idem-{uuid.uuid4().hex}"
    barrier = threading.Barrier(concurrency)
    start_times: List[float] = []
    start_lock = threading.Lock()

    def worker() -> Tuple[int, Optional[int], float, Optional[str]]:
        barrier.wait()
        with start_lock:
            if not start_times:
                start_times.append(time.perf_counter())
        st, body, elapsed_ms, err = dispatch_bench_alert(
            base_url,
            token,
            station_id,
            extra_headers={"X-Idempotency-Key": idem_key},
        )
        api_code = body.get("code") if isinstance(body, dict) else None
        return st, api_code, elapsed_ms, err

    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(worker) for _ in range(concurrency)]
        results = [f.result() for f in futures]
    end_ts = time.perf_counter()
    wall_s = end_ts - (start_times[0] if start_times else end_ts)

    latencies: List[float] = []
    http_counts: Dict[str, int] = {}
    api_counts: Dict[str, int] = {}
    for st, api_code, elapsed_ms, _ in results:
        latencies.append(elapsed_ms)
        http_counts[str(st)] = http_counts.get(str(st), 0) + 1
        if api_code is not None:
            api_counts[str(api_code)] = api_counts.get(str(api_code), 0) + 1

    res = summarize_latencies(latencies, wall_s)
    res.update(
        {
            "idempotencyKey": idem_key,
            "concurrency": concurrency,
            "totalRequests": concurrency,
            "httpStatusCodes": http_counts,
            "apiCodes": api_counts,
            "success200Count": http_counts.get("200", 0),
            "conflict409Count": http_counts.get("409", 0),
        }
    )
    return res


def get_ingest_stats(base_url: str, token: str) -> Dict[str, Any]:
    status, _, body, _, err = http_request(base_url, "GET", "/api/v1/ingest/stats", token=token, timeout=15.0)
    if err or status != 200 or not isinstance(body, dict):
        return {}
    return body.get("data") or {}


def wait_for_ingest_drain(base_url: str, token: str, timeout_s: float = 30.0) -> Tuple[bool, Dict[str, Any]]:
    deadline = time.time() + timeout_s
    last_stats: Dict[str, Any] = {}
    while time.time() < deadline:
        last_stats = get_ingest_stats(base_url, token)
        q_size = last_stats.get("queueSize")
        if q_size is not None and int(q_size) == 0:
            return True, last_stats
        time.sleep(0.25)
    return False, last_stats


def run_async_ingest_test(
    base_url: str,
    token: str,
    station_code: str,
    batches: int = 50,
    batch_size: int = 40,
) -> Dict[str, Any]:
    stats_before = get_ingest_stats(base_url, token)
    base_dt = datetime.datetime(2026, 11, 1, 0, 0, 0)

    # Pre-build 50 batches x 40 unique timestamp records = 2000 records
    payloads: List[Dict[str, Any]] = []
    for b in range(batches):
        recs = []
        for j in range(batch_size):
            idx = b * batch_size + j
            rec_time = (base_dt + datetime.timedelta(minutes=idx)).strftime("%Y-%m-%d %H:%M:%S")
            recs.append(
                {
                    "stationCode": station_code,
                    "recordTime": rec_time,
                    "flowCount": 600 + (idx % 500),
                    "avgSpeed": round(32.0 + (idx % 20) * 0.5, 2),
                    "occupancy": round(25.0 + (idx % 30) * 0.5, 2),
                }
            )
        payloads.append({"records": recs, "syncFlush": False})

    barrier = threading.Barrier(batches)
    start_times: List[float] = []
    start_lock = threading.Lock()

    def worker(batch_idx: int) -> Tuple[int, Optional[int], float, Optional[str]]:
        barrier.wait()
        with start_lock:
            if not start_times:
                start_times.append(time.perf_counter())
        status, _, body, elapsed_ms, err = http_request(
            base_url,
            "POST",
            "/api/v1/ingest/traffic",
            token=token,
            json_body=payloads[batch_idx],
            timeout=30.0,
        )
        api_code = body.get("code") if isinstance(body, dict) else None
        return status, api_code, elapsed_ms, err

    with concurrent.futures.ThreadPoolExecutor(max_workers=batches) as pool:
        futures = [pool.submit(worker, i) for i in range(batches)]
        results = [f.result() for f in futures]
    submit_end_ts = time.perf_counter()
    submit_wall_s = submit_end_ts - (start_times[0] if start_times else submit_end_ts)

    # R16: Poll /api/v1/ingest/stats until queueSize == 0 before cleanup
    drain_t0 = time.perf_counter()
    drained, stats_after = wait_for_ingest_drain(base_url, token, timeout_s=30.0)
    # Small grace period for final flush counter update
    if drained:
        time.sleep(0.3)
        stats_after = get_ingest_stats(base_url, token)
    drain_ms = (time.perf_counter() - drain_t0) * 1000.0
    total_e2e_s = time.perf_counter() - (start_times[0] if start_times else submit_end_ts)

    latencies: List[float] = []
    http_counts: Dict[str, int] = {}
    api_counts: Dict[str, int] = {}
    errors: List[str] = []
    accepted_202 = 0
    for st, api_code, elapsed_ms, err in results:
        latencies.append(elapsed_ms)
        http_counts[str(st)] = http_counts.get(str(st), 0) + 1
        if api_code is not None:
            api_counts[str(api_code)] = api_counts.get(str(api_code), 0) + 1
        if err:
            errors.append(err)
        elif st == 202:
            accepted_202 += 1

    total_records = batches * batch_size
    persisted_key = None
    for candidate in ("persistedCount", "flushedCount", "totalPersisted", "totalFlushed"):
        if candidate in stats_after:
            persisted_key = candidate
            break
    persisted_delta = None
    if persisted_key is not None:
        persisted_delta = int(stats_after.get(persisted_key, 0)) - int(stats_before.get(persisted_key, 0))

    res = summarize_latencies(latencies, submit_wall_s)
    res.update(
        {
            "batches": batches,
            "batchSize": batch_size,
            "totalRecordsSubmitted": total_records,
            "accepted202Count": accepted_202,
            "httpStatusCodes": http_counts,
            "apiCodes": api_counts,
            "recordsPerSecIngestAccept": round(total_records / submit_wall_s, 2) if submit_wall_s > 0 else 0.0,
            "recordsPerSecEndToEnd": round(total_records / total_e2e_s, 2) if total_e2e_s > 0 else 0.0,
            "drainTimeMs": round(drain_ms, 2),
            "drainedCleanly": drained,
            "statsBefore": stats_before,
            "statsAfter": stats_after,
            "persistedDelta": persisted_delta,
        }
    )
    if errors:
        res["sampleErrors"] = errors[:5]
    return res


def run_rate_limit_test(base_url: str, max_attempts: int = 25) -> Dict[str, Any]:
    """
    R10: Run LAST in script. Probes /api/v1/auth/login (limit: 20/60s per IP)
    using a non-existent probe account to verify HTTP 429 + Retry-After header.
    """
    http_counts: Dict[str, int] = {}
    first_429_at: Optional[int] = None
    retry_after_values: List[str] = []
    content_types_on_429: List[str] = []
    latencies: List[float] = []

    t0 = time.perf_counter()
    for attempt in range(1, max_attempts + 1):
        status, headers, _, elapsed_ms, _ = http_request(
            base_url,
            "POST",
            "/api/v1/auth/login",
            json_body={"username": "bench_ratelimit_probe_nonexistent", "password": "invalid_probe_password"},
            timeout=15.0,
        )
        latencies.append(elapsed_ms)
        http_counts[str(status)] = http_counts.get(str(status), 0) + 1
        if status == 429:
            if first_429_at is None:
                first_429_at = attempt
            if "retry-after" in headers:
                retry_after_values.append(headers["retry-after"])
            if "content-type" in headers:
                content_types_on_429.append(headers["content-type"])
    wall_s = time.perf_counter() - t0

    res = summarize_latencies(latencies, wall_s)
    res.update(
        {
            "endpoint": "/api/v1/auth/login",
            "totalAttempts": max_attempts,
            "httpStatusCodes": http_counts,
            "count429": http_counts.get("429", 0),
            "first429AtAttempt": first_429_at,
            "retryAfterHeaders": retry_after_values[:5],
            "contentTypesOn429": content_types_on_429[:5],
            "hasValidRetryAfter": any(v.isdigit() and int(v) > 0 for v in retry_after_values),
            "hasJsonContentTypeOn429": any("application/json" in ct.lower() for ct in content_types_on_429),
        }
    )
    return res


def pct_improvement(before: float, after: float, higher_is_better: bool = True) -> str:
    if before is None or after is None or before == 0:
        return "N/A"
    if higher_is_better:
        ratio = after / before
        pct = ((after - before) / before) * 100.0
        return f"{pct:+.1f}% ({ratio:.2f}x)"
    else:
        pct = ((before - after) / before) * 100.0
        return f"-{pct:.1f}%" if pct >= 0 else f"+{abs(pct):.1f}%"


def generate_markdown_report(
    baseline: Optional[Dict[str, Any]],
    full_result: Dict[str, Any],
    assertions: List[Dict[str, Any]],
    report_path: Path,
) -> None:
    lines: List[str] = []
    lines.append("# UTFP 第一期高并发核心优化与压测量化对比报告 (v1.6)")
    lines.append("")
    lines.append(f"- **生成时间**: `{full_result.get('timestamp')}`")
    lines.append(f"- **目标服务**: `{full_result.get('baseUrl')}`")
    mw = full_result.get("middlewareStatusEnd") or {}
    lines.append(f"- **缓存模式**: `{mw.get('cacheMode', 'UNKNOWN')}` (`redisOnline={mw.get('redisOnline')}`)")
    if baseline:
        lines.append(f"- **基线数据时间**: `{baseline.get('timestamp')}`")
    lines.append("")

    # Assertions Summary
    passed_cnt = sum(1 for a in assertions if a["passed"])
    lines.append(f"## 1. 自动化验收断言总览 ({passed_cnt}/{len(assertions)} 通过)")
    lines.append("")
    lines.append("| 验收项 | 状态 | 实测详情 |")
    lines.append("| :--- | :---: | :--- |")
    for a in assertions:
        badge = "PASS" if a["passed"] else "FAIL"
        lines.append(f"| {a['name']} | **{badge}** | {a['detail']} |")
    lines.append("")

    # Scenario 1 comparison
    lines.append("## 2. 场景 1：大屏高并发读与 SingleFlight 击穿合并 (`/api/v1/dashboard/summary`)")
    lines.append("")
    b_cold = (baseline or {}).get("dashboardColdRead") or {}
    f_cold = full_result.get("dashboardColdRead") or {}
    b_warm = (baseline or {}).get("dashboardWarmRead") or {}
    f_warm = full_result.get("dashboardWarmRead") or {}

    lines.append("### 2.1 缓存驱逐后 100 并发冷读（防缓存击穿）")
    lines.append("")
    lines.append("| 指标 | 优化前 (Baseline) | 优化后 (v1.6) | 改善幅度 |")
    lines.append("| :--- | :---: | :---: | :---: |")
    lines.append(f"| 吞吐量 (QPS) | {b_cold.get('qps', 'N/A')} | {f_cold.get('qps', 'N/A')} | {pct_improvement(b_cold.get('qps', 0), f_cold.get('qps', 0), True)} |")
    lines.append(f"| P50 耗时 (ms) | {b_cold.get('p50Ms', 'N/A')} | {f_cold.get('p50Ms', 'N/A')} | {pct_improvement(b_cold.get('p50Ms', 0), f_cold.get('p50Ms', 0), False)} |")
    lines.append(f"| P95 耗时 (ms) | {b_cold.get('p95Ms', 'N/A')} | {f_cold.get('p95Ms', 'N/A')} | {pct_improvement(b_cold.get('p95Ms', 0), f_cold.get('p95Ms', 0), False)} |")
    lines.append(f"| P99 耗时 (ms) | {b_cold.get('p99Ms', 'N/A')} | {f_cold.get('p99Ms', 'N/A')} | {pct_improvement(b_cold.get('p99Ms', 0), f_cold.get('p99Ms', 0), False)} |")
    lines.append(f"| 总耗时 Wall (ms) | {b_cold.get('wallTimeMs', 'N/A')} | {f_cold.get('wallTimeMs', 'N/A')} | {pct_improvement(b_cold.get('wallTimeMs', 0), f_cold.get('wallTimeMs', 0), False)} |")
    cm_delta = f_cold.get("cacheMetricsDelta") or {}
    lines.append(
        f"| SingleFlight 合并指标 | N/A (无保护，100次并发回源) | `ΔdbLoads={cm_delta.get('dbLoads')}`, `Δcoalesced={cm_delta.get('singleFlightCoalesced')}`, `Δhits={cm_delta.get('hits')}` | 回源次数 100 -> {cm_delta.get('dbLoads')} |"
    )
    lines.append("")

    lines.append("### 2.2 热缓存 100 并发稳态读（500 请求）")
    lines.append("")
    lines.append("| 指标 | 优化前 (Baseline) | 优化后 (v1.6) | 改善幅度 |")
    lines.append("| :--- | :---: | :---: | :---: |")
    lines.append(f"| 吞吐量 (QPS) | {b_warm.get('qps', 'N/A')} | {f_warm.get('qps', 'N/A')} | {pct_improvement(b_warm.get('qps', 0), f_warm.get('qps', 0), True)} |")
    lines.append(f"| P50 耗时 (ms) | {b_warm.get('p50Ms', 'N/A')} | {f_warm.get('p50Ms', 'N/A')} | {pct_improvement(b_warm.get('p50Ms', 0), f_warm.get('p50Ms', 0), False)} |")
    lines.append(f"| P95 耗时 (ms) | {b_warm.get('p95Ms', 'N/A')} | {f_warm.get('p95Ms', 'N/A')} | {pct_improvement(b_warm.get('p95Ms', 0), f_warm.get('p95Ms', 0), False)} |")
    lines.append(f"| P99 耗时 (ms) | {b_warm.get('p99Ms', 'N/A')} | {f_warm.get('p99Ms', 'N/A')} | {pct_improvement(b_warm.get('p99Ms', 0), f_warm.get('p99Ms', 0), False)} |")
    lines.append("")

    # Scenario 2: Async ingest
    ingest = full_result.get("asyncIngest") or {}
    lines.append("## 3. 场景 2：高并发异步上报削峰 (`/api/v1/ingest/traffic`)")
    lines.append("")
    lines.append("| 指标 | 实测值 |")
    lines.append("| :--- | :--- |")
    lines.append(f"| 并发规模 | {ingest.get('batches')} 并发 × {ingest.get('batchSize')} 条/批 = **{ingest.get('totalRecordsSubmitted')} 条** |")
    lines.append(f"| HTTP 202 受理结果 | `{ingest.get('httpStatusCodes')}` (202 成功: {ingest.get('accepted202Count')}/{ingest.get('batches')}) |")
    lines.append(f"| 202 接口受理延迟 | P50 `{ingest.get('p50Ms')} ms` / P95 `{ingest.get('p95Ms')} ms` / P99 `{ingest.get('p99Ms')} ms` |")
    lines.append(f"| 上报受理吞吐 | `{ingest.get('recordsPerSecIngestAccept')} records/s` (Wall `{ingest.get('wallTimeMs')} ms`) |")
    lines.append(f"| 后台队列排空耗时 | `{ingest.get('drainTimeMs')} ms` (`drainedCleanly={ingest.get('drainedCleanly')}`) |")
    lines.append(f"| 端到端落库吞吐 | `{ingest.get('recordsPerSecEndToEnd')} records/s` (`persistedDelta={ingest.get('persistedDelta')}`) |")
    lines.append("")

    # Scenario 3: Alert optimistic lock + Idempotent
    b_ol = (baseline or {}).get("alertOptimisticLock") or {}
    f_ol = full_result.get("alertOptimisticLock") or {}
    f_idem = full_result.get("idempotentDedup") or {}
    lines.append("## 4. 场景 3：工单乐观锁并发防覆盖 & `@Idempotent` 幂等防重")
    lines.append("")
    lines.append("| 测试项 | 优化前 (Baseline) | 优化后 (v1.6) |")
    lines.append("| :--- | :--- | :--- |")
    lines.append(
        f"| 20 并发处置同一工单 (`PUT /alerts/{{id}}/handle`) | HTTP `{b_ol.get('httpStatusCodes', 'N/A')}` (静默覆盖 `{b_ol.get('silentOverwriteCount', 'N/A')}` 次) | HTTP `{f_ol.get('httpStatusCodes', 'N/A')}` (静默覆盖 `{f_ol.get('silentOverwriteCount', 'N/A')}` 次) |"
    )
    lines.append(
        f"| 10 并发同 `X-Idempotency-Key` 派单 (`POST /alerts/dispatch`) | N/A | HTTP `{f_idem.get('httpStatusCodes', 'N/A')}` (仅 1 次成功) |"
    )
    lines.append("")

    # Scenario 4: Rate Limit
    rl = full_result.get("rateLimit") or {}
    lines.append("## 5. 场景 4：全局 `@RateLimit` 限流与 `Retry-After` 响应头验证")
    lines.append("")
    lines.append("| 指标 | 实测值 |")
    lines.append("| :--- | :--- |")
    lines.append(f"| 探测接口 | `{rl.get('endpoint')}` (连续 {rl.get('totalAttempts')} 次请求) |")
    lines.append(f"| HTTP 状态码分布 | `{rl.get('httpStatusCodes')}` |")
    lines.append(f"| 首次触发 429 | 第 `{rl.get('first429AtAttempt')}` 次请求 |")
    lines.append(f"| `Retry-After` 响应头样本 | `{rl.get('retryAfterHeaders')}` (`hasValidRetryAfter={rl.get('hasValidRetryAfter')}`) |")
    lines.append(f"| 429 `Content-Type` | `{rl.get('contentTypesOn429')}` |")
    lines.append("")

    # Clean DB & ThreadPool observability
    lines.append("## 6. 数据清理与中间件水位验证")
    lines.append("")
    lines.append(f"- 临时卡口 `{BENCH_STATION_CODE}` 清理状态: `cleaned={full_result.get('benchStationCleaned')}`")
    lines.append(f"- 压测前后启用卡口总数: `{full_result.get('stationsBefore')}` -> `{full_result.get('stationsAfter')}`")
    lines.append(f"- 压测前后流量记录总数: `{full_result.get('totalRecordsBefore')}` -> `{full_result.get('totalRecordsAfter')}`")
    lines.append(f"- 压测前后大屏基线汇总: `before={json.dumps(full_result.get('summaryBefore'), ensure_ascii=False)}` -> `after={json.dumps(full_result.get('summaryAfter'), ensure_ascii=False)}`")
    if "threadPools" in mw:
        lines.append(f"- 结束时线程池水位 (`threadPools`): `{json.dumps(mw.get('threadPools'), ensure_ascii=False)}`")
    if "cacheMetrics" in mw:
        lines.append(f"- 结束时缓存统计 (`cacheMetrics`): `{json.dumps(mw.get('cacheMetrics'), ensure_ascii=False)}`")
    lines.append("")

    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text("\n".join(lines), encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="UTFP High-Concurrency Benchmark Suite (v1.6)")
    parser.add_argument("--mode", choices=["baseline", "full"], required=True, help="Benchmark mode")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="Backend base URL")
    parser.add_argument("--username", default="admin", help="Admin username")
    parser.add_argument("--password", default="admin123", help="Admin password")
    parser.add_argument("--baseline-json", default=str(DEFAULT_BASELINE_JSON), help="Path to baseline JSON")
    parser.add_argument("--report-md", default=str(DEFAULT_REPORT_MD), help="Path to v1.6 comparison report MD")
    parser.add_argument("--full-json", default="", help="Optional path to save full mode JSON")
    args = parser.parse_args()

    base_url = args.base_url.rstrip("/")
    baseline_path = Path(args.baseline_json)
    report_path = Path(args.report_md)

    print(f"[BENCH] Mode={args.mode} | Target={base_url}")
    health = wait_for_health(base_url, timeout_s=30.0)
    print(f"[BENCH] Health OK: {health}")

    token = login_admin(base_url, args.username, args.password)
    print("[BENCH] Admin authenticated successfully.")

    # Clean up any leftover BENCH-TMP from previous interrupted runs
    pre_cleaned = cleanup_existing_bench_stations(base_url, token)
    if pre_cleaned:
        print(f"[BENCH] Cleaned {pre_cleaned} leftover {BENCH_STATION_CODE} station(s).")

    summary_before = get_dashboard_summary(base_url, token)
    stations_before_list = list_stations(base_url, token)
    stations_before = len(stations_before_list)
    records_before = count_all_station_records(base_url, token, stations_before_list)
    mw_start = get_middleware_status(base_url, token)
    print(f"[BENCH] Baseline state: stations={stations_before}, records={records_before}, cacheMode={mw_start.get('cacheMode')}, redisOnline={mw_start.get('redisOnline')}")

    print("[BENCH] Warming up JVM (20 requests)...")
    warmup_stats = warmup_jvm(base_url, token, count=20)
    print(f"[BENCH] Warmup done: avg={warmup_stats['avgMs']}ms, errors={warmup_stats['errors']}")

    temp_station_id: Optional[int] = None
    result: Dict[str, Any] = {
        "timestamp": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "mode": args.mode,
        "baseUrl": base_url,
        "stationsBefore": stations_before,
        "totalRecordsBefore": records_before,
        "summaryBefore": {
            "totalStations": summary_before.get("totalStations"),
            "totalFlow": summary_before.get("totalFlow"),
            "pendingAlerts": summary_before.get("pendingAlerts"),
        },
        "middlewareStatusStart": mw_start,
        "warmup": warmup_stats,
    }

    assertions: List[Dict[str, Any]] = []

    try:
        temp_station = create_bench_station(base_url, token)
        temp_station_id = int(temp_station["id"])
        print(f"[BENCH] Created temp station {BENCH_STATION_CODE} (id={temp_station_id}).")

        # Scenario 1: Dashboard Cold/Evicted + Warm Read
        print("[BENCH] Scenario 1a: Dashboard cold/evicted read (100 concurrent Barrier)...")
        cold_res = run_dashboard_cold_read(base_url, token, temp_station_id, concurrency=100)
        result["dashboardColdRead"] = cold_res
        print(
            f"[BENCH]   Cold Read: QPS={cold_res['qps']}, P50={cold_res['p50Ms']}ms, "
            f"P95={cold_res['p95Ms']}ms, P99={cold_res['p99Ms']}ms, HTTP={cold_res['httpStatusCodes']}, "
            f"cacheDelta={cold_res.get('cacheMetricsDelta')}"
        )

        print("[BENCH] Scenario 1b: Dashboard warm read (100 concurrent x 5 = 500 requests)...")
        warm_res = run_dashboard_warm_read(base_url, token, concurrency=100, requests_per_worker=5)
        result["dashboardWarmRead"] = warm_res
        print(
            f"[BENCH]   Warm Read: QPS={warm_res['qps']}, P50={warm_res['p50Ms']}ms, "
            f"P95={warm_res['p95Ms']}ms, P99={warm_res['p99Ms']}ms, HTTP={warm_res['httpStatusCodes']}"
        )

        if args.mode == "full":
            cm_delta = cold_res.get("cacheMetricsDelta") or {}
            d_db = cm_delta.get("dbLoads")
            d_sf = cm_delta.get("singleFlightCoalesced")
            d_hits = cm_delta.get("hits")
            sf_ok = (
                cold_res["successCount"] == 100
                and d_db == 1
                and d_sf is not None
                and d_hits is not None
                and (d_sf + d_hits) == 99
            )
            assertions.append(
                {
                    "name": "R12 SingleFlight 击穿合并 (100并发)",
                    "passed": sf_ok,
                    "detail": f"200={cold_res['successCount']}/100, ΔdbLoads={d_db}, Δcoalesced={d_sf}, Δhits={d_hits} (期望 ΔdbLoads==1 且 Δcoalesced+Δhits==99)",
                }
            )

            # Scenario 2: High-concurrency async ingest (50 batches x 40 = 2000 records)
            print("[BENCH] Scenario 2: Async ingest peak-shaving (50 concurrent x 40 = 2000 records)...")
            ingest_res = run_async_ingest_test(base_url, token, BENCH_STATION_CODE, batches=50, batch_size=40)
            result["asyncIngest"] = ingest_res
            print(
                f"[BENCH]   Async Ingest: HTTP={ingest_res['httpStatusCodes']}, P95={ingest_res['p95Ms']}ms, "
                f"acceptRate={ingest_res['recordsPerSecIngestAccept']} rec/s, drained={ingest_res['drainedCleanly']} "
                f"({ingest_res['drainTimeMs']}ms), persistedDelta={ingest_res['persistedDelta']}"
            )
            ingest_ok = (
                ingest_res["accepted202Count"] == 50
                and ingest_res["drainedCleanly"]
                and (ingest_res["persistedDelta"] is None or ingest_res["persistedDelta"] >= 2000)
            )
            assertions.append(
                {
                    "name": "R6/R14/R16 异步削峰上报 (50x40=2000条)",
                    "passed": ingest_ok,
                    "detail": f"HTTP202={ingest_res['accepted202Count']}/50, P95={ingest_res['p95Ms']}ms, drained={ingest_res['drainedCleanly']}, persistedDelta={ingest_res['persistedDelta']}",
                }
            )

            # Scenario 3a: Alert Optimistic Lock (20 concurrent handle)
            print("[BENCH] Scenario 3a: Alert optimistic lock (20 concurrent handle)...")
            ol_res = run_alert_optimistic_lock_test(
                base_url, token, temp_station_id, concurrency=20, include_version=True
            )
            result["alertOptimisticLock"] = ol_res
            print(
                f"[BENCH]   Optimistic Lock: HTTP={ol_res['httpStatusCodes']}, "
                f"silentOverwrites={ol_res['silentOverwriteCount']}, enrichedHasVersion={ol_res['enrichedHasVersion']}"
            )
            ol_ok = ol_res["success200Count"] == 1 and ol_res["conflict409Count"] == 19
            assertions.append(
                {
                    "name": "R3 工单乐观锁防并发覆盖 (20并发)",
                    "passed": ol_ok,
                    "detail": f"HTTP={ol_res['httpStatusCodes']}, enrichedHasVersion={ol_res['enrichedHasVersion']} (期望严格 1x200 + 19x409)",
                }
            )

            # Scenario 3b: @Idempotent deduplication (10 concurrent dispatch with same X-Idempotency-Key)
            print("[BENCH] Scenario 3b: @Idempotent dedup (10 concurrent same X-Idempotency-Key)...")
            idem_res = run_idempotent_dedup_test(base_url, token, temp_station_id, concurrency=10)
            result["idempotentDedup"] = idem_res
            print(f"[BENCH]   Idempotent Dedup: HTTP={idem_res['httpStatusCodes']}")
            idem_ok = idem_res["success200Count"] == 1 and idem_res["conflict409Count"] == 9
            assertions.append(
                {
                    "name": "R5 @Idempotent 幂等防重 (10并发同Key)",
                    "passed": idem_ok,
                    "detail": f"HTTP={idem_res['httpStatusCodes']} (期望严格 1x200 + 9x409)",
                }
            )
        else:
            # Baseline mode: Test 2 - Alert silent overwrite observation
            print("[BENCH] Test 2 (Baseline): Alert concurrent handle (20 concurrent Barrier)...")
            ol_res = run_alert_optimistic_lock_test(
                base_url, token, temp_station_id, concurrency=20, include_version=False
            )
            result["alertOptimisticLock"] = ol_res
            print(
                f"[BENCH]   Alert Concurrent Handle: HTTP={ol_res['httpStatusCodes']}, "
                f"silentOverwrites={ol_res['silentOverwriteCount']}"
            )

    finally:
        cleaned = False
        if temp_station_id is not None:
            if args.mode == "full":
                # R16: ensure ingest queue is completely drained before deleting BENCH-TMP
                drained, _ = wait_for_ingest_drain(base_url, token, timeout_s=15.0)
                if not drained:
                    print("[BENCH] WARN: ingest queue did not reach 0 before cleanup timeout.")
            cleaned = delete_bench_station(base_url, token, temp_station_id)
            print(f"[BENCH] Cleanup DELETE /api/v1/stations/{temp_station_id} -> {cleaned}")
        remaining = [
            s for s in list_stations(base_url, token, keyword=BENCH_STATION_CODE)
            if s.get("stationCode") == BENCH_STATION_CODE
        ]
        result["benchStationCleaned"] = cleaned and (len(remaining) == 0)
        stations_after_list = list_stations(base_url, token)
        result["stationsAfter"] = len(stations_after_list)
        result["totalRecordsAfter"] = count_all_station_records(base_url, token, stations_after_list)
        summary_after = get_dashboard_summary(base_url, token)
        result["summaryAfter"] = {
            "totalStations": summary_after.get("totalStations"),
            "totalFlow": summary_after.get("totalFlow"),
            "pendingAlerts": summary_after.get("pendingAlerts"),
        }
        result["middlewareStatusEnd"] = get_middleware_status(base_url, token)

    # Scenario 4 (Full only): Rate Limit check LAST (R10) — runs after cleanup so login IP limit never disrupts admin calls
    if args.mode == "full":
        print("[BENCH] Scenario 4 (LAST per R10): Rate limit check on /api/v1/auth/login...")
        rl_res = run_rate_limit_test(base_url, max_attempts=25)
        result["rateLimit"] = rl_res
        print(
            f"[BENCH]   Rate Limit: HTTP={rl_res['httpStatusCodes']}, first429={rl_res['first429AtAttempt']}, "
            f"Retry-After={rl_res['retryAfterHeaders']}, Content-Type={rl_res['contentTypesOn429']}"
        )
        rl_ok = rl_res["count429"] > 0 and rl_res["hasValidRetryAfter"] and rl_res["hasJsonContentTypeOn429"]
        assertions.append(
            {
                "name": "R8/R10/R15 全局限流 429 + Retry-After + JSON",
                "passed": rl_ok,
                "detail": f"HTTP={rl_res['httpStatusCodes']}, first429={rl_res['first429AtAttempt']}, Retry-After={rl_res['retryAfterHeaders']}, Content-Type={rl_res['contentTypesOn429']}",
            }
        )

        # Clean DB assertion
        clean_ok = (
            result["benchStationCleaned"]
            and (result["stationsBefore"] == result["stationsAfter"])
            and (result["totalRecordsBefore"] == result["totalRecordsAfter"])
            and (result["summaryBefore"] == result["summaryAfter"])
        )
        assertions.append(
            {
                "name": "R10/R16 临时卡口 BENCH-TMP 零残留清理",
                "passed": clean_ok,
                "detail": f"cleaned={result['benchStationCleaned']}, stations {result['stationsBefore']}->{result['stationsAfter']}, records {result['totalRecordsBefore']}->{result['totalRecordsAfter']}, summary={result['summaryAfter']}",
            }
        )
        result["assertions"] = assertions

    if args.mode == "baseline":
        baseline_path.parent.mkdir(parents=True, exist_ok=True)
        baseline_path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"[BENCH] Saved baseline JSON -> {baseline_path}")
        return 0
    else:
        baseline_data = None
        if baseline_path.exists():
            try:
                baseline_data = json.loads(baseline_path.read_text(encoding="utf-8"))
            except Exception as ex:
                print(f"[BENCH] WARN: could not read baseline JSON ({baseline_path}): {ex}")
        generate_markdown_report(baseline_data, result, assertions, report_path)
        print(f"[BENCH] Generated v1.6 comparison report -> {report_path}")
        if args.full_json:
            p = Path(args.full_json)
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
            print(f"[BENCH] Saved full JSON -> {p}")
        failed = [a for a in assertions if not a["passed"]]
        if failed:
            print(f"[BENCH] FAILED {len(failed)}/{len(assertions)} assertions:")
            for a in failed:
                print(f"  - {a['name']}: {a['detail']}")
            return 1
        print(f"[BENCH] ALL {len(assertions)}/{len(assertions)} assertions PASSED.")
        return 0


if __name__ == "__main__":
    sys.exit(main())
