"""Replay the fixed and monthly Bollinger price bands on the same Bybit ledger."""
from bisect import bisect_right
from concurrent.futures import ProcessPoolExecutor
from dataclasses import replace
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import urlopen
import argparse
import json
import multiprocessing
import statistics
import sys

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
ARCHIVE = ROOT.parent / "reversible_grid_4555_5y_20261012" / "data"
SHARED = ROOT.parent / "price_band_rebalance_20261028"
REFERENCE = ROOT.parent / "price_band_rebalance_20261028_add05pp"
sys.path.insert(0, str(SHARED))
from audit import audit
from engine import Config, simulate
from prepare_data import sha256
from validate_export import policy_check, rows

FULL_START = 1633132800000  # 2021-10-02 UTC
RECENT_START = 1727827200000  # 2024-10-02 UTC
END = 1790899200000  # 2026-10-02 UTC, exclusive
MONTHS = 20
DEVIATIONS = 2
BAND_MULTIPLIER = 2
BASE = Config(mode="direct", target_mode="price_band", lower_price=60_000, upper_price=200_000)
THRESHOLDS = (("5pp", .05), ("2pp", .02), ("1pp", .01), ("0p5pp", .005))
WINDOWS = {}
BANDS = None


def epoch_ms(timestamp):
    return timestamp.value // 1_000_000


def utc_string(milliseconds):
    return pd.to_datetime(milliseconds, unit="ms", utc=True).isoformat()


def read_public_json(name, endpoint, params, refresh):
    path = ROOT / f"{name}.json"
    if path.exists() and not refresh:
        return json.loads(path.read_text())
    request = endpoint + "?" + urlencode(params)
    with urlopen(request, timeout=20) as response:
        payload = json.load(response)
    if name == "bybit_monthly" and payload.get("retCode") != 0:
        raise ValueError(payload.get("retMsg"))
    if name == "binance_warmup" and not isinstance(payload, list):
        raise ValueError(payload)
    path.write_text(json.dumps(payload, indent=2) + "\n")
    return payload


def month_bands(refresh):
    binance = read_public_json(
        "binance_warmup", "https://data-api.binance.vision/api/v3/klines",
        dict(symbol="BTCUSDT", interval="1M", startTime=1580515200000,
             endTime=1625097599999, limit=100), refresh,
    )
    bybit = read_public_json(
        "bybit_monthly", "https://api.bybit.com/v5/market/kline",
        dict(category="spot", symbol="BTCUSDT", interval="M", end=END - 1, limit=100),
        refresh,
    )["result"]["list"]
    sources = {}
    for venue, data in (("Binance", binance), ("Bybit", bybit)):
        for row in data:
            start = int(row[0])
            date = pd.to_datetime(start, unit="ms", utc=True)
            if date >= pd.Timestamp("2026-10-01", tz="UTC"):
                continue
            if date.day != 1 or date != date.normalize() or start in sources:
                raise ValueError(f"Invalid or duplicate monthly open: {venue} {date}")
            close = float(row[4])
            if not np.isfinite(close) or close <= 0:
                raise ValueError(f"Invalid monthly close: {venue} {date}")
            sources[start] = (venue, close)
    expected = [
        epoch_ms(month) for month in pd.date_range("2020-02-01", "2026-09-01", freq="MS", tz="UTC")
    ]
    if sorted(sources) != expected:
        raise ValueError("Incomplete or unexpected monthly close history")
    month_index = sorted(sources)
    close_series = [sources[ts][1] for ts in month_index]
    bands = []
    for next_month in range(MONTHS, len(month_index) + 1):
        first = next_month - MONTHS
        start = pd.to_datetime(month_index[next_month - 1], unit="ms", utc=True) + pd.offsets.MonthBegin()
        sample = close_series[first:next_month]
        mean = statistics.fmean(sample)
        std = statistics.pstdev(sample)
        lower = BAND_MULTIPLIER * (mean - DEVIATIONS * std)
        upper = BAND_MULTIPLIER * (mean + DEVIATIONS * std)
        if not lower < upper:
            raise ValueError(f"Degenerate monthly Bollinger band for {start}")
        bands.append(dict(
            month=start.strftime("%Y-%m"), effective_ms=epoch_ms(start),
            first_input_month=utc_string(month_index[first])[:7],
            last_input_month=utc_string(month_index[next_month - 1])[:7],
            binance_months=sum(sources[ts][0] == "Binance" for ts in month_index[first:next_month]),
            sma=mean, population_std=std, lower=lower, upper=upper,
        ))
    return pd.DataFrame(bands), sources


def load_archive(monthly_sources):
    manifest = json.loads((ARCHIVE / "manifest.json").read_text())
    if (manifest["start_ms"], manifest["end_exclusive_ms"]) != (FULL_START, END):
        raise ValueError("Unexpected frozen archive date range")
    for name in ("bybit_1m.csv.gz", "funding.csv"):
        if sha256(ARCHIVE / name) != manifest["files"][name]["sha256"]:
            raise ValueError(f"Frozen archive checksum mismatch: {name}")
    bars = pd.read_csv(ARCHIVE / "bybit_1m.csv.gz")
    funding = pd.read_csv(ARCHIVE / "funding.csv")
    if not np.array_equal(bars.timestamp_ms, np.arange(FULL_START, END, 60_000)):
        raise ValueError("Missing, duplicate or unsorted minute bars")
    if not np.array_equal(funding.timestamp_ms, np.arange(FULL_START, END, 8 * 3_600_000)):
        raise ValueError("Missing, duplicate or unsorted funding settlements")
    if not np.isfinite(bars.to_numpy()).all() or not np.isfinite(funding.rate).all():
        raise ValueError("Non-finite minute prices or funding rates")
    for asset in ("spot", "linear", "mark"):
        low, high = bars[f"{asset}_low"], bars[f"{asset}_high"]
        for point in ("open", "close"):
            values = bars[f"{asset}_{point}"]
            if not ((low > 0) & (low <= values) & (values <= high)).all():
                raise ValueError(f"Invalid {asset} OHLC")
    full_month_closes = 0
    for month, (source, close) in monthly_sources.items():
        next_month = epoch_ms(pd.to_datetime(month, unit="ms", utc=True) + pd.offsets.MonthBegin())
        if FULL_START <= next_month - 60_000 < END:
            archive_close = bars.spot_close.iloc[(next_month - 60_000 - FULL_START) // 60_000]
            if source != "Bybit" or not np.isclose(archive_close, close, rtol=0, atol=.01):
                raise ValueError(f"Monthly close differs from frozen Bybit minutes: {utc_string(month)}")
            full_month_closes += 1
    return bars, funding, dict(
        price_source=manifest["source"], archive=str(ARCHIVE), files=manifest["files"],
        start_utc=utc_string(FULL_START), end_exclusive_utc=utc_string(END),
        minute_rows=len(bars), funding_rows=len(funding), bybit_monthly_closes_checked=full_month_closes,
        monthly_inputs={name: sha256(ROOT / name) for name in ("binance_warmup.json", "bybit_monthly.json")},
        research_code={p.name: sha256(p) for p in (Path(__file__), SHARED / "engine.py",
                                                  SHARED / "audit.py", SHARED / "validate_export.py")},
    )


def schedule(start):
    epochs = BANDS.effective_ms.to_list()
    limits = list(zip(BANDS.lower, BANDS.upper))
    current = bisect_right(epochs, start) - 1
    if current < 0:
        raise ValueError("Missing band at start")
    return {start: limits[current], **{ts: band for ts, band in zip(epochs, limits) if start < ts < END}}


def run_case(window, style, threshold_label, cfg):
    bars, funding = WINDOWS[window]
    start = int(bars.timestamp_ms.iloc[0])
    bands = schedule(start) if style == "boll2x" else None
    suffix = "allow_long" if cfg.allow_perp_long else "short_only"
    name = f"{window}_{style}_{threshold_label}_{suffix}" if style != "hold" else f"{window}_hold"
    result, trades, settlements, daily, _, _ = simulate(bars, funding, cfg, name, price_bands=bands)
    result.update(window=window, style=style, threshold_label=threshold_label, overlay=suffix,
                  rebalance_count=sum(trade["kind"] == "rebalance" for trade in trades),
                  initial_contract_trades=sum(trade["kind"] == "initial" for trade in trades))
    out = ROOT / "outputs"
    for label, records in (("trades", trades), ("settlements", settlements), ("daily", daily)):
        pd.DataFrame(records).to_csv(out / f"{name}_{label}.csv", index=False)
    trades, settlements, daily = (rows(out / f"{name}_{label}.csv")
                                  for label in ("trades", "settlements", "daily"))
    keys = sorted(bands) if bands is not None else None
    bounds_at = None
    bounds = None
    if bands is not None:
        def bounds_at(ts):
            return bands[keys[bisect_right(keys, ts) - 1]]
        # Array alignment from monthly UTC timestamps is independent of the engine's per-bar updates.
        effective = BANDS.effective_ms.to_numpy()
        idx = np.searchsorted(effective, bars.timestamp_ms.to_numpy(), side="right") - 1
        bounds = (BANDS.lower.to_numpy()[idx], BANDS.upper.to_numpy()[idx])
        spot = bars.spot_open.to_numpy()
        result.update(target_full_pct=float(np.mean(spot <= bounds[0])),
                      target_zero_pct=float(np.mean(spot >= bounds[1])),
                      target_mean=float(np.clip((bounds[1]-spot)/(bounds[1]-bounds[0]), 0, 1).mean()))
    check = audit(result, trades, settlements, daily, bounds_at=bounds_at)
    check.update(policy_check(result, trades, settlements, bars, funding, bounds=bounds))
    print(name, f"return={result['total_return']:.4%}", f"DD={result['max_drawdown']:.4%}",
          f"rebalances={result['rebalance_count']}", flush=True)
    return result, check


def verify_original(results):
    original = {row["id"]: row for row in json.loads((REFERENCE / "results.json").read_text())}
    checked = 0
    for row in results:
        if row["window"] != "2y" or row["style"] not in ("fixed", "hold"):
            continue
        old_key = "two_year_hold" if row["style"] == "hold" else "two_year_" + row["threshold_label"]
        if row["style"] == "fixed" and row["overlay"] == "allow_long":
            old_key += "_allow_long"
        for metric in ("final_equity", "total_return", "max_drawdown", "funding_net", "fees", "rebalance_count"):
            np.testing.assert_allclose(row[metric], original[old_key][metric], rtol=0, atol=1e-8,
                                       err_msg=f"{old_key}: {metric}")
        checked += 1
    if checked != 9:
        raise ValueError("Incomplete reproduction of the frozen two-year baseline")
    return checked


def main():
    global BANDS
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--refresh-monthly", action="store_true")
    args = parser.parse_args()
    BANDS, monthly_sources = month_bands(args.refresh_monthly)
    bars, funding, manifest = load_archive(monthly_sources)
    BANDS.to_csv(ROOT / "monthly_bands.csv", index=False)
    pd.DataFrame([dict(month=utc_string(ts)[:7], source=venue, close=close)
                  for ts, (venue, close) in sorted(monthly_sources.items())]).to_csv(
                      ROOT / "monthly_closes.csv", index=False)
    (ROOT / "data_manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    WINDOWS["5y"] = bars, funding
    WINDOWS["2y"] = (bars.loc[bars.timestamp_ms >= RECENT_START], funding.loc[funding.timestamp_ms >= RECENT_START])
    jobs = []
    for window in WINDOWS:
        jobs.append((window, "hold", "hold", replace(BASE, mode="spot")))
        for label, threshold in THRESHOLDS:
            for allow_long in (False, True):
                cfg = replace(BASE, threshold=threshold, allow_perp_long=allow_long)
                for style in ("fixed", "boll2x"):
                    jobs.append((window, style, label, cfg))
    (ROOT / "outputs").mkdir(exist_ok=True)
    with ProcessPoolExecutor(max_workers=args.workers, mp_context=multiprocessing.get_context("fork")) as pool:
        futures = [pool.submit(run_case, *job) for job in jobs]
        outputs = [job.result() for job in futures]
    results, checks = map(list, zip(*outputs))
    reproduced = verify_original(results)
    (ROOT / "results.json").write_text(json.dumps(results, indent=2, allow_nan=False) + "\n")
    pd.DataFrame([{k:v for k,v in row.items() if k != "config"} for row in results]).to_csv(
        ROOT / "results.csv", index=False, float_format="%.12g")
    (ROOT / "audit.json").write_text(json.dumps(dict(
        scenarios=len(checks), historical_baselines_reproduced=reproduced,
        minute_decisions=sum(check["minutes_checked"] for check in checks), checks=checks,
    ), indent=2) + "\n")
    print(f"PASS: {len(checks)} scenarios and {reproduced} historical baseline matches", flush=True)


if __name__ == "__main__":
    main()
