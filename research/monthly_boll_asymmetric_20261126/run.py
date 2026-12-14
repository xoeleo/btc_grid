"""Replay a doubled monthly Bollinger upper distance and standard lower distance."""
from concurrent.futures import ProcessPoolExecutor
from dataclasses import replace
from pathlib import Path
import argparse
import json
import multiprocessing
import sys

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "monthly_boll_rebalance_20261126"
PREVIOUS = ROOT.parent / "monthly_boll_zero_floor_20261126"
sys.path.insert(0, str(SOURCE))
import run as replay

FORMULA = "lower=max(0,SMA(20)-2*population_std(20)); upper=SMA(20)+4*population_std(20)"


def asymmetric_bands(monthly):
    bands = monthly.copy()
    bands["unclipped_lower"] = bands.sma - 2 * bands.population_std
    bands["lower"] = bands.unclipped_lower.clip(lower=0)
    bands["upper"] = bands.sma + 4 * bands.population_std
    return bands


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workers", type=int, default=16)
    args = parser.parse_args()
    initial, monthly_sources = replay.month_bands(refresh=False)
    bars, funding, manifest = replay.load_archive(monthly_sources)
    bands = asymmetric_bands(initial)
    previous_bands = pd.read_csv(PREVIOUS / "monthly_bands.csv")
    np.testing.assert_array_equal(bands.effective_ms, previous_bands.effective_ms)
    np.testing.assert_allclose(bands.upper, previous_bands.upper, rtol=0, atol=1e-8)
    assert ((0 <= bands.lower) & (bands.lower < bands.upper)).all()
    bands.to_csv(ROOT / "monthly_bands.csv", index=False)
    manifest.update(
        runner_sha256=replay.sha256(Path(__file__)),
        band_formula=FORMULA,
        monthly_input_directory=str(SOURCE),
        compared_results_sha256=replay.sha256(PREVIOUS / "results.json"),
        zero_floor_months=int((bands.unclipped_lower < 0).sum()),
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
    baselines = [row for row in json.loads((PREVIOUS / "results.json").read_text()) if row["style"] != "boll2x"]
    all_results = baselines + results
    (ROOT / "results.json").write_text(json.dumps(all_results, indent=2, allow_nan=False) + "\n")
    pd.DataFrame([{key: value for key, value in row.items() if key != "config"} for row in all_results]).to_csv(
        ROOT / "results.csv", index=False, float_format="%.12g")
    evidence = dict(scenarios=len(checks), unchanged_baselines=len(baselines),
                    minute_decisions=sum(check["minutes_checked"] for check in checks), checks=checks)
    (ROOT / "audit.json").write_text(json.dumps(evidence, indent=2) + "\n")
    print(f"PASS: {len(checks)} asymmetric-band scenarios and {len(baselines)} reused baseline results", flush=True)


if __name__ == "__main__":
    main()
