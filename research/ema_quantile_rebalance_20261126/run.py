"""Replay monthly price bands from EMA200-relative daily close quantiles."""
from concurrent.futures import ProcessPoolExecutor
from dataclasses import replace
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import urlopen
import argparse
import json
import multiprocessing
import sys

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "monthly_boll_rebalance_20261126"
REFERENCE = ROOT.parent / "monthly_boll_asymmetric_20261126"
sys.path.insert(0, str(SOURCE))
import run as replay

DAY_MS = 86_400_000
EMA_DAYS = 200
QUANTILE_DAYS = 730
QUANTILES = (0.10, 0.90)
WARMUP_START = 1514764800000  # 2018-01-01 UTC
FORMULA = "EMA200 * exp(Q10/Q90 of log(daily close / daily EMA200), past 730 completed days)"


def public_rows(name, endpoint, params, bybit=False):
    path = ROOT / f"{name}.json"
    if path.exists():
        payload = json.loads(path.read_text())
    else:
        with urlopen(endpoint + "?" + urlencode(params), timeout=20) as response:
            payload = json.load(response)
    if bybit:
        if payload.get("retCode") != 0:
            raise ValueError(f"Bybit: {payload.get('retMsg')}")
        rows = payload["result"]["list"]
    else:
        rows = payload
    if not isinstance(rows, list) or not rows:
        raise ValueError(f"Empty or invalid daily K-lines: {name}")
    if not path.exists():
        path.write_text(json.dumps(payload, separators=(",", ":")) + "\n")
    return rows


def daily_closes(bars):
    bybit_endpoint = "https://api.bybit.com/v5/market/kline"
    binance_endpoint = "https://data-api.binance.vision/api/v3/klines"
    bybit = public_rows("bybit_warmup", bybit_endpoint, dict(
        category="spot", symbol="BTCUSDT", interval="D", end=replay.FULL_START - 1, limit=1000,
    ), bybit=True)
    bybit_start = min(int(row[0]) for row in bybit)
    validate_bybit = sorted(int(row[0]) for row in bybit)
    np.testing.assert_array_equal(validate_bybit, np.arange(bybit_start, replay.FULL_START, DAY_MS))

    binance = []
    for start in range(WARMUP_START, bybit_start, 1000 * DAY_MS):
        end = min(start + 1000 * DAY_MS, bybit_start)
        binance.extend(public_rows(f"binance_warmup_{start}", binance_endpoint, dict(
            symbol="BTCUSDT", interval="1d", startTime=start, endTime=end - 1, limit=1000,
        )))
    warmup = [
        dict(open_ms=int(row[0]), close=float(row[4]), source=source)
        for source, rows in (("Binance daily", binance), ("Bybit daily", bybit))
        for row in rows
    ]
    archive = pd.DataFrame(dict(
        open_ms=bars.timestamp_ms.to_numpy()[::1440],
        close=bars.spot_close.to_numpy()[1439::1440],
        source="Bybit archived minutes",
    ))
    days = pd.concat([pd.DataFrame(warmup), archive], ignore_index=True)
    days = days.sort_values("open_ms").reset_index(drop=True)
    np.testing.assert_array_equal(days.open_ms, np.arange(WARMUP_START, replay.END, DAY_MS))
    if not (np.isfinite(days.close) & (days.close > 0)).all():
        raise ValueError("Invalid daily closes")
    days["closed_ms"] = days.open_ms + DAY_MS
    days["ema200"] = days.close.ewm(span=EMA_DAYS, adjust=False, min_periods=EMA_DAYS).mean()
    days["log_deviation"] = np.log(days.close / days.ema200)
    return days


def monthly_bands(days, schedule):
    rolling = days.log_deviation.rolling(QUANTILE_DAYS)
    days["q10"] = rolling.quantile(QUANTILES[0])
    days["q90"] = rolling.quantile(QUANTILES[1])
    records = []
    for published in schedule.effective_ms:
        last = int(np.searchsorted(days.closed_ms, published, side="right") - 1)
        row = days.iloc[last]
        assert int(row.closed_ms) == published
        sample = days.iloc[last - QUANTILE_DAYS + 1:last + 1]
        assert len(sample) == QUANTILE_DAYS and int(sample.closed_ms.max()) <= published
        np.testing.assert_allclose(np.quantile(sample.log_deviation, QUANTILES),
                                   [row.q10, row.q90], rtol=0, atol=1e-12)
        price = float(row.ema200)
        records.append(dict(
            month=replay.utc_string(published)[:7], effective_ms=published,
            anchor_last_close=replay.utc_string(int(row.open_ms))[:10],
            first_input_day=replay.utc_string(int(sample.open_ms.iloc[0]))[:10],
            anchor=price, q10_log=float(row.q10), q90_log=float(row.q90),
            binance_days=int((sample.source == "Binance daily").sum()),
            lower=price * np.exp(row.q10), upper=price * np.exp(row.q90),
        ))
    result = pd.DataFrame(records)
    assert ((result.lower > 0) & (result.upper > result.lower)).all()
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workers", type=int, default=16)
    args = parser.parse_args()
    schedule, monthly_sources = replay.month_bands(refresh=False)
    bars, funding, manifest = replay.load_archive(monthly_sources)
    days = daily_closes(bars)
    bands = monthly_bands(days, schedule)
    days.to_csv(ROOT / "daily_inputs.csv", index=False)
    bands.to_csv(ROOT / "monthly_bands.csv", index=False)
    manifest.update(
        runner_sha256=replay.sha256(Path(__file__)),
        band_formula=FORMULA,
        ema_span=EMA_DAYS, quantile_days=QUANTILE_DAYS, quantiles=QUANTILES,
        source_rows=days.source.value_counts().to_dict(),
        daily_inputs_sha256=replay.sha256(ROOT / "daily_inputs.csv"),
        pre_archive_inputs={p.name: replay.sha256(p) for p in ROOT.glob("*warmup*.json")},
        compared_results_sha256=replay.sha256(REFERENCE / "results.json"),
    )
    (ROOT / "data_manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")

    replay.ROOT = ROOT
    replay.BANDS = bands
    replay.WINDOWS.update({
        "5y": (bars, funding),
        "2y": (bars.loc[bars.timestamp_ms >= replay.RECENT_START],
               funding.loc[funding.timestamp_ms >= replay.RECENT_START]),
    })
    (ROOT / "outputs").mkdir(exist_ok=True)
    jobs = [
        (window, "boll2x", label, replace(replay.BASE, threshold=threshold, allow_perp_long=allow_long))
        for window in replay.WINDOWS
        for label, threshold in replay.THRESHOLDS
        for allow_long in (False, True)
    ]
    with ProcessPoolExecutor(max_workers=args.workers, mp_context=multiprocessing.get_context("fork")) as pool:
        futures = [pool.submit(replay.run_case, *job) for job in jobs]
        results, checks = map(list, zip(*(future.result() for future in futures)))
    for row in results:
        row["band_formula"] = FORMULA
    baselines = [row for row in json.loads((REFERENCE / "results.json").read_text()) if row["style"] != "boll2x"]
    all_results = baselines + results
    (ROOT / "results.json").write_text(json.dumps(all_results, indent=2, allow_nan=False) + "\n")
    pd.DataFrame([{key: value for key, value in row.items() if key != "config"} for row in all_results]).to_csv(
        ROOT / "results.csv", index=False, float_format="%.12g")
    evidence = dict(scenarios=len(checks), unchanged_baselines=len(baselines),
                    minute_decisions=sum(check["minutes_checked"] for check in checks), checks=checks)
    (ROOT / "audit.json").write_text(json.dumps(evidence, indent=2) + "\n")
    print(f"PASS: {len(checks)} EMA-quantile scenarios and {len(baselines)} reused baseline results", flush=True)


if __name__ == "__main__":
    main()
