#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Convert PeMS08-format traffic CSV files into UTFP standard import CSV format.

Target UTFP CSV schema:
    station_code,record_time,flow_count,avg_speed,occupancy
where record_time is formatted as YYYY-MM-DD HH:MM:SS.

Examples:
    # Self-test demo mode (generates sample PeMS08 CSV, converts & validates)
    python scripts/convert_pems.py --demo

    # Convert a PeMS08 CSV using inline station mapping
    python scripts/convert_pems.py --input pems08.csv --output utfp_import.csv \
        --station-map "0=JN-001,1=JN-002,2=JN-003"

    # Convert using a JSON station mapping file and mph -> km/h + 5min -> hourly scaling
    python scripts/convert_pems.py --input pems08.csv --output utfp_import.csv \
        --station-map station_map.json --speed-unit mph --flow-multiplier 12
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import sys
import tempfile
from datetime import datetime, timedelta
from pathlib import Path
from typing import Dict, List, Optional, Tuple

OUTPUT_HEADER = ["station_code", "record_time", "flow_count", "avg_speed", "occupancy"]

DEFAULT_STATION_MAP: Dict[str, str] = {
    "0": "JN-001",
    "1": "JN-002",
    "2": "JN-003",
    "3": "JN-004",
    "4": "JN-005",
    "5": "JN-006",
    "6": "JN-007",
    "7": "JN-008",
}

COLUMN_ALIASES: Dict[str, List[str]] = {
    "time": ["record_time", "timestamp", "time", "datetime", "date_time", "ts"],
    "station": [
        "station_code",
        "station",
        "station_id",
        "detector_id",
        "sensor_id",
        "node_id",
        "id",
    ],
    "flow": ["flow_count", "flow", "total_flow", "volume", "veh_count", "count"],
    "speed": ["avg_speed", "speed", "mean_speed", "velocity"],
    "occupancy": ["occupancy", "avg_occupancy", "occ"],
}

TIMESTAMP_FORMATS = (
    "%Y-%m-%d %H:%M:%S",
    "%Y-%m-%dT%H:%M:%S",
    "%Y-%m-%dT%H:%M:%SZ",
    "%Y-%m-%d %H:%M",
    "%Y/%m/%d %H:%M:%S",
    "%Y/%m/%d %H:%M",
    "%m/%d/%Y %H:%M:%S",
    "%m/%d/%Y %H:%M",
    "%Y%m%d%H%M%S",
    "%Y%m%d%H%M",
)

MPH_TO_KMH = 1.60934


def parse_station_map(raw: Optional[str]) -> Dict[str, str]:
    """Parse --station-map from a JSON file path, inline JSON, or k=v,k=v pairs."""
    if not raw:
        return dict(DEFAULT_STATION_MAP)

    raw_stripped = raw.strip()
    path = Path(raw_stripped)
    if path.exists() and path.is_file():
        data = json.loads(path.read_text(encoding="utf-8-sig"))
        if not isinstance(data, dict):
            raise ValueError(f"Station map JSON file must contain an object: {path}")
        return {str(k).strip(): str(v).strip() for k, v in data.items()}

    if raw_stripped.startswith("{"):
        data = json.loads(raw_stripped)
        if not isinstance(data, dict):
            raise ValueError("Inline station map JSON must be an object.")
        return {str(k).strip(): str(v).strip() for k, v in data.items()}

    mapping: Dict[str, str] = {}
    for pair in raw_stripped.split(","):
        pair = pair.strip()
        if not pair:
            continue
        if "=" in pair:
            k, v = pair.split("=", 1)
        elif ":" in pair:
            k, v = pair.split(":", 1)
        else:
            raise ValueError(
                f"Invalid station map entry '{pair}'. Use JSON or 'src=dst,src2=dst2'."
            )
        mapping[k.strip()] = v.strip()
    if not mapping:
        raise ValueError("Station map is empty.")
    return mapping


def resolve_column(fieldnames: List[str], canonical: str) -> Optional[str]:
    """Find the matching input header name for a canonical PeMS08 field."""
    normalized = {name.strip().lower(): name for name in fieldnames if name is not None}
    for alias in COLUMN_ALIASES[canonical]:
        if alias in normalized:
            return normalized[alias]
    return None


def parse_timestamp(value: str) -> str:
    """Normalize a timestamp string (or Unix epoch seconds) to YYYY-MM-DD HH:MM:SS."""
    text = value.strip()
    if not text:
        raise ValueError("Empty timestamp")

    # Handle numeric Unix timestamp
    if re.fullmatch(r"\d+(\.\d+)?", text) and len(text.split(".")[0]) >= 10:
        ts_num = float(text)
        if ts_num > 1e12:
            ts_num /= 1000.0
        return datetime.fromtimestamp(ts_num).strftime("%Y-%m-%d %H:%M:%S")

    # Trim fractional seconds or trailing timezone offset like +08:00
    cleaned = re.sub(r"\.\d+", "", text)
    cleaned = re.sub(r"[+-]\d{2}:\d{2}$", "", cleaned)

    for fmt in TIMESTAMP_FORMATS:
        try:
            dt = datetime.strptime(cleaned, fmt)
            return dt.strftime("%Y-%m-%d %H:%M:%S")
        except ValueError:
            continue

    raise ValueError(f"Unrecognized timestamp format: '{value}'")


def map_station_code(raw_station: str, station_map: Dict[str, str], strict: bool = False) -> str:
    """Map a PeMS08 station/detector/sensor identifier to a UTFP station_code."""
    key = raw_station.strip()
    if not key:
        raise ValueError("Empty station identifier")
    if key in station_map:
        return station_map[key]
    if re.fullmatch(r"JN-\d{3,}", key, flags=re.IGNORECASE):
        return key.upper()
    if strict:
        raise ValueError(f"Station '{key}' not found in station_map")
    # Graceful deterministic fallback for integer sensor IDs
    if key.isdigit():
        idx = (int(key) % 8) + 1
        return f"JN-{idx:03d}"
    return key


def convert_pems_csv(
    input_path: Path,
    output_path: Path,
    station_map: Dict[str, str],
    speed_unit: str = "kmh",
    flow_multiplier: float = 1.0,
    occ_scale: str = "auto",
    strict_station: bool = False,
    skip_invalid: bool = True,
) -> Tuple[int, int, List[str]]:
    """Convert a PeMS08 CSV into UTFP import CSV format.

    Returns:
        (converted_count, skipped_count, warnings)
    """
    if not input_path.exists():
        raise FileNotFoundError(f"Input file not found: {input_path}")

    with input_path.open("r", encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        if not reader.fieldnames:
            raise ValueError(f"Input CSV has no header row: {input_path}")

        col_time = resolve_column(reader.fieldnames, "time")
        col_station = resolve_column(reader.fieldnames, "station")
        col_flow = resolve_column(reader.fieldnames, "flow")
        col_speed = resolve_column(reader.fieldnames, "speed")
        col_occ = resolve_column(reader.fieldnames, "occupancy")

        missing = [
            name
            for name, col in [
                ("time", col_time),
                ("station", col_station),
                ("flow", col_flow),
                ("speed", col_speed),
            ]
            if col is None
        ]
        if missing:
            raise ValueError(
                f"Missing required column(s) {missing} in {reader.fieldnames}. "
                f"Supported aliases: { {k: COLUMN_ALIASES[k] for k in missing} }"
            )

        raw_rows: List[Tuple[str, str, int, float, float]] = []
        occ_values: List[float] = []
        warnings: List[str] = []
        skipped = 0

        for line_no, row in enumerate(reader, start=2):
            try:
                station_code = map_station_code(
                    row[col_station] or "", station_map, strict=strict_station
                )
                record_time = parse_timestamp(row[col_time] or "")
                flow_raw = float((row[col_flow] or "").strip())
                speed_raw = float((row[col_speed] or "").strip())
                occ_raw = (
                    float((row[col_occ] or "0").strip())
                    if col_occ is not None and (row.get(col_occ) or "").strip() != ""
                    else 0.0
                )

                if flow_raw < 0:
                    raise ValueError(f"Negative flow: {flow_raw}")
                if speed_raw < 0:
                    raise ValueError(f"Negative speed: {speed_raw}")
                if occ_raw < 0:
                    raise ValueError(f"Negative occupancy: {occ_raw}")

                flow_count = int(round(flow_raw * flow_multiplier))
                avg_speed = speed_raw * MPH_TO_KMH if speed_unit == "mph" else speed_raw
                avg_speed = max(0.0, min(160.0, avg_speed))

                occ_values.append(occ_raw)
                raw_rows.append((station_code, record_time, flow_count, avg_speed, occ_raw))
            except Exception as exc:  # noqa: BLE001
                skipped += 1
                msg = f"Line {line_no}: {exc}"
                warnings.append(msg)
                if not skip_invalid:
                    raise ValueError(msg) from exc

    # Decide occupancy scaling (ratio 0..1 -> percentage 0..100)
    scale_occ_100 = False
    if occ_scale == "ratio":
        scale_occ_100 = True
    elif occ_scale == "auto" and occ_values:
        max_occ = max(occ_values)
        if 0.0 < max_occ <= 1.0:
            scale_occ_100 = True

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(OUTPUT_HEADER)
        for station_code, record_time, flow_count, avg_speed, occ_val in raw_rows:
            occ_pct = occ_val * 100.0 if scale_occ_100 else occ_val
            occ_pct = max(0.0, min(100.0, occ_pct))
            writer.writerow(
                [
                    station_code,
                    record_time,
                    flow_count,
                    f"{avg_speed:.2f}",
                    f"{occ_pct:.2f}",
                ]
            )

    return len(raw_rows), skipped, warnings


def validate_utfp_csv(csv_path: Path) -> Dict[str, object]:
    """Validate a converted UTFP standard import CSV file."""
    with csv_path.open("r", encoding="utf-8-sig", newline="") as f:
        reader = csv.reader(f)
        header = next(reader, None)
        if header != OUTPUT_HEADER:
            raise AssertionError(f"Header mismatch: expected {OUTPUT_HEADER}, got {header}")

        rows = 0
        stations = set()
        seen_keys = set()
        for line_no, row in enumerate(reader, start=2):
            if len(row) != 5:
                raise AssertionError(f"Line {line_no}: expected 5 columns, got {len(row)}")
            code, ts, flow_s, speed_s, occ_s = row
            if not code:
                raise AssertionError(f"Line {line_no}: empty station_code")
            datetime.strptime(ts, "%Y-%m-%d %H:%M:%S")
            flow = int(flow_s)
            speed = float(speed_s)
            occ = float(occ_s)
            if flow < 0:
                raise AssertionError(f"Line {line_no}: negative flow {flow}")
            if not (0.0 <= speed <= 160.0):
                raise AssertionError(f"Line {line_no}: speed out of range {speed}")
            if not (0.0 <= occ <= 100.0):
                raise AssertionError(f"Line {line_no}: occupancy out of range {occ}")
            key = (code, ts)
            if key in seen_keys:
                raise AssertionError(f"Line {line_no}: duplicate (station_code, record_time) {key}")
            seen_keys.add(key)
            stations.add(code)
            rows += 1

    return {
        "rows": rows,
        "stations": sorted(stations),
        "header": header,
    }


def run_demo(output_override: Optional[Path] = None) -> int:
    """Generate sample PeMS08 CSV data, convert it, and validate the output."""
    base_time = datetime(2026, 12, 20, 8, 15, 0)
    sample_detectors = [
        ("0", 1480, 17.5, 0.72),
        ("1", 1320, 21.8, 0.64),
        ("2", 1210, 24.3, 0.59),
        ("3", 995, 29.1, 0.48),
        ("4", 930, 32.0, 0.45),
        ("5", 680, 46.5, 0.28),
        ("6", 740, 43.2, 0.31),
        ("7", 610, 48.0, 0.25),
    ]

    with tempfile.TemporaryDirectory(prefix="utfp_pems_demo_") as tmpdir:
        tmp = Path(tmpdir)
        sample_in = tmp / "pems08_sample.csv"
        out_path = output_override if output_override else (tmp / "utfp_demo_output.csv")

        with sample_in.open("w", encoding="utf-8", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["timestamp", "sensor_id", "flow", "speed", "occupancy"])
            for step in range(4):
                ts = (base_time + timedelta(minutes=15 * step)).strftime("%Y-%m-%d %H:%M:%S")
                for sid, base_flow, base_spd, base_occ in sample_detectors:
                    flow = base_flow + step * 25
                    speed = round(max(10.0, base_spd - step * 0.6), 2)
                    occ = round(min(0.95, base_occ + step * 0.015), 4)
                    writer.writerow([ts, sid, flow, speed, occ])

        converted, skipped, warnings = convert_pems_csv(
            input_path=sample_in,
            output_path=out_path,
            station_map=DEFAULT_STATION_MAP,
            speed_unit="kmh",
            flow_multiplier=1.0,
            occ_scale="auto",
        )
        summary = validate_utfp_csv(out_path)
        assert converted == 32 and skipped == 0, f"Unexpected demo result: {converted}/{skipped}"
        assert summary["rows"] == 32, f"Unexpected validated row count: {summary['rows']}"

        print("[DEMO PASS] PeMS08 -> UTFP conversion verified.")
        print(f"  Converted rows : {converted} (skipped: {skipped})")
        print(f"  Validated hdr  : {','.join(summary['header'])}")
        print(f"  Stations ({len(summary['stations'])})   : {', '.join(summary['stations'])}")
        print("  Sample output  :")
        lines = out_path.read_text(encoding="utf-8").splitlines()
        for line in lines[:5]:
            print(f"    {line}")
        if output_override:
            print(f"  Saved output   : {output_override}")
        if warnings:
            print(f"  Warnings       : {warnings}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Convert PeMS08 CSV traffic data into UTFP standard import CSV format."
    )
    parser.add_argument("--input", "-i", type=Path, help="Path to input PeMS08-format CSV file.")
    parser.add_argument("--output", "-o", type=Path, help="Path to output UTFP import CSV file.")
    parser.add_argument(
        "--station-map",
        "-m",
        type=str,
        default=None,
        help="Optional station mapping: JSON file path, inline JSON, or '0=JN-001,1=JN-002'.",
    )
    parser.add_argument(
        "--speed-unit",
        choices=["kmh", "mph"],
        default="kmh",
        help="Input speed unit (default: kmh; set mph to convert to km/h).",
    )
    parser.add_argument(
        "--flow-multiplier",
        type=float,
        default=1.0,
        help="Scale factor for flow values (e.g. 12 to convert 5-min count to veh/h).",
    )
    parser.add_argument(
        "--occ-scale",
        choices=["auto", "percent", "ratio"],
        default="auto",
        help="Occupancy scaling: auto (0..1 -> 0..100), percent (keep), or ratio (x100).",
    )
    parser.add_argument(
        "--strict-station",
        action="store_true",
        help="Reject rows whose station ID is not explicitly present in station-map.",
    )
    parser.add_argument(
        "--fail-fast",
        action="store_true",
        help="Abort immediately on first invalid row instead of skipping.",
    )
    parser.add_argument(
        "--demo",
        action="store_true",
        help="Run built-in self-test: generate sample PeMS08 CSV, convert, and validate.",
    )
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.demo:
        return run_demo(output_override=args.output)

    if not args.input or not args.output:
        parser.error("Both --input and --output are required unless --demo is specified.")

    station_map = parse_station_map(args.station_map)
    converted, skipped, warnings = convert_pems_csv(
        input_path=args.input,
        output_path=args.output,
        station_map=station_map,
        speed_unit=args.speed_unit,
        flow_multiplier=args.flow_multiplier,
        occ_scale=args.occ_scale,
        strict_station=args.strict_station,
        skip_invalid=not args.fail_fast,
    )
    print(f"Converted {converted} row(s) to {args.output} (skipped: {skipped}).")
    if warnings:
        print(f"First {min(5, len(warnings))} warning(s):")
        for w in warnings[:5]:
            print(f"  - {w}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
