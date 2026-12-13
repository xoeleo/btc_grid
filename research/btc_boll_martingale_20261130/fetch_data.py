"""Build a continuous BTCUSDT perpetual series from Binance public archives."""

from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
import io
import json
from pathlib import Path
import time
from zipfile import ZipFile

import numpy as np
import pandas as pd
import requests

ROOT = Path(__file__).resolve().parent
DATA = ROOT / "data"
BASE = "https://data.binance.vision/data/futures/um"
START = pd.Timestamp("2020-12-01", tz="UTC")
MONTH = pd.Timestamp("2026-11-01", tz="UTC")
END = pd.Timestamp("2026-11-30", tz="UTC")
BAR_MS = 900_000
COLUMNS = ["open", "high", "low", "close"]


def download(url):
    for attempt in range(4):
        try:
            response = requests.get(url, timeout=25)
            response.raise_for_status()
            return response.content
        except requests.RequestException as exc:
            if attempt == 3 or getattr(exc.response, "status_code", None) == 404:
                raise
            time.sleep(2**attempt)


def archive(job):
    kind, period, frequency, interval = job
    label = "fundingRate" if kind == "fundingRate" else interval
    filename = f"BTCUSDT-{label}-{period}.zip"
    subfolder = "" if kind == "fundingRate" else f"{interval}/"
    url = f"{BASE}/{frequency}/{kind}/BTCUSDT/{subfolder}{filename}"
    folder = DATA / "raw" / kind / label
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / filename
    checksum = path.with_suffix(".zip.CHECKSUM")
    if kind == "fundingRate":
        prior = ROOT.parent / "cycle_position_grid_20261012/data/raw/fundingRate" / filename
        if prior.exists() and prior.with_suffix(".zip.CHECKSUM").exists():
            path, checksum = prior, prior.with_suffix(".zip.CHECKSUM")
    if not checksum.exists():
        checksum.write_bytes(download(url + ".CHECKSUM"))
    expected = checksum.read_text().split()[0]
    payload = path.read_bytes() if path.exists() else download(url)
    if sha256(payload).hexdigest() != expected:
        raise ValueError(f"SHA-256 mismatch: {url}")
    if not path.exists():
        path.write_bytes(payload)
    with ZipFile(io.BytesIO(payload)) as archive_file:
        names = archive_file.namelist()
        if len(names) != 1 or not names[0].endswith(".csv"):
            raise ValueError(f"Unexpected zip contents: {url}")
        csv = archive_file.read(names[0])
    if kind == "fundingRate":
        frame = pd.read_csv(io.BytesIO(csv)).rename(
            columns={"calc_time": "actual_ms", "last_funding_rate": "funding_rate"}
        )[["actual_ms", "funding_rate"]]
    else:
        header = 0 if csv.split(b",", 1)[0] in {b"open_time", b"Open time"} else None
        frame = pd.read_csv(io.BytesIO(csv), header=header, usecols=range(5))
        frame.columns = ["timestamp_ms", *COLUMNS]
    return frame, {"url": url, "sha256": expected}


def fetch_batch(jobs):
    result = []
    with ThreadPoolExecutor(max_workers=16) as pool:
        for i, value in enumerate(pool.map(archive, jobs), 1):
            result.append(value)
            if i % 30 == 0 or i == len(jobs):
                print(f"Archives verified: {i}/{len(jobs)}", flush=True)
    return result


def covered_bars(frame, kind, expected, sources):
    frame = frame.sort_values("timestamp_ms")
    missing = np.setdiff1d(expected, frame.timestamp_ms)
    days = pd.to_datetime(missing, unit="ms", utc=True).strftime("%Y-%m-%d").unique()
    for day in days:
        needed = missing[pd.to_datetime(missing, unit="ms", utc=True).strftime("%Y-%m-%d") == day]
        repaired = pd.DataFrame(columns=frame.columns)
        for interval in ("15m", "1m"):
            try:
                patch, source = archive((kind, day, "daily", interval))
            except requests.HTTPError as exc:
                if exc.response.status_code == 404:
                    continue
                raise
            sources.append(source)
            if interval == "1m":
                patch["bar"] = patch.timestamp_ms // BAR_MS * BAR_MS
                grouped = patch.sort_values("timestamp_ms").groupby("bar")
                patch = grouped.agg(
                    open=("open", "first"), high=("high", "max"), low=("low", "min"),
                    close=("close", "last"), count=("timestamp_ms", "nunique"),
                )
                patch = patch[patch["count"] == 15][COLUMNS].rename_axis("timestamp_ms").reset_index()
            repaired = patch[patch.timestamp_ms.isin(needed)]
            frame = pd.concat([frame, repaired], ignore_index=True)
            needed = np.setdiff1d(needed, repaired.timestamp_ms)
            if not len(needed):
                break
    frame = frame.sort_values("timestamp_ms").reset_index(drop=True)
    if not np.array_equal(frame.timestamp_ms.to_numpy(), expected):
        still_missing = np.setdiff1d(expected, frame.timestamp_ms)
        raise ValueError((kind, len(frame), len(expected), still_missing[:20].tolist()))
    if not (
        np.isfinite(frame[COLUMNS]).all().all()
        and (frame.low > 0).all()
        and (frame.high >= frame[["open", "close"]].max(axis=1)).all()
        and (frame.low <= frame[["open", "close"]].min(axis=1)).all()
    ):
        raise ValueError(f"Invalid OHLC: {kind}")
    return frame


def main():
    kinds = ("klines", "markPriceKlines", "fundingRate")
    months = pd.date_range(START, MONTH, freq="MS", inclusive="left")
    days = pd.date_range(MONTH, END, freq="D", inclusive="left")
    jobs = [(kind, ts.strftime("%Y-%m"), "monthly", "15m") for ts in months for kind in kinds]
    jobs += [(kind, ts.strftime("%Y-%m-%d"), "daily", "15m") for ts in days for kind in kinds[:2]]
    results = fetch_batch(jobs)
    sources = [source for _, source in results]
    parts = {kind: [] for kind in kinds}
    for job, (frame, _) in zip(jobs, results):
        parts[job[0]].append(frame)

    start_ms, month_ms, end_ms = [ts.value // 10**6 for ts in (START, MONTH, END)]
    funding_url = (
        "https://fapi.binance.com/fapi/v1/fundingRate?"
        f"symbol=BTCUSDT&startTime={month_ms}&endTime={end_ms-1}&limit=1000"
    )
    recent_path = DATA / "funding_november.json"
    if not recent_path.exists():
        recent_path.write_bytes(download(funding_url))
    recent = recent_path.read_bytes()
    sources.append({"url": funding_url, "sha256": sha256(recent).hexdigest()})
    extra = pd.DataFrame(json.loads(recent)).rename(
        columns={"fundingTime": "actual_ms", "fundingRate": "funding_rate", "markPrice": "funding_mark"}
    )[["actual_ms", "funding_rate", "funding_mark"]].apply(pd.to_numeric)
    funding = pd.concat([*parts["fundingRate"], extra], ignore_index=True).sort_values("actual_ms")
    funding["timestamp_ms"] = funding.actual_ms // BAR_MS * BAR_MS
    expected_funding = np.arange(start_ms, end_ms, 8 * 3600 * 1000)
    if not (
        np.array_equal(funding.timestamp_ms.to_numpy(), expected_funding)
        and (funding.actual_ms - funding.timestamp_ms).between(0, 999).all()
        and np.isfinite(funding.funding_rate).all()
    ):
        raise ValueError(f"Funding coverage or time offset: {len(funding)} / {len(expected_funding)}")

    expected = np.arange(start_ms, end_ms, BAR_MS)
    traded = covered_bars(pd.concat(parts["klines"]), "klines", expected, sources)
    mark = covered_bars(pd.concat(parts["markPriceKlines"]), "markPriceKlines", expected, sources)
    bars = traded.merge(mark.add_prefix("mark_"), left_on="timestamp_ms", right_on="mark_timestamp_ms")
    bars = bars.drop(columns="mark_timestamp_ms").merge(funding, on="timestamp_ms", how="left")
    bars["funding_mark"] = bars.funding_mark.fillna(bars.mark_open)
    bars["funding_rate"] = bars.funding_rate.fillna(0.0)
    data_path = DATA / "bars.csv.gz"
    bars.to_csv(data_path, index=False, compression={"method": "gzip", "mtime": 0})
    manifest = {
        "first_open_utc": START.isoformat(),
        "end_exclusive_utc": END.isoformat(),
        "bars_15m": len(bars),
        "funding_events": len(funding),
        "data_sha256": sha256(data_path.read_bytes()).hexdigest(),
        "archives": sorted(sources, key=lambda value: value["url"]),
    }
    (DATA / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Verified {len(bars):,} continuous candles and {len(funding):,} funding events")


if __name__ == "__main__":
    main()
