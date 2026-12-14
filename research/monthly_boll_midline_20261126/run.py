"""Replay the user-confirmed doubling of Bollinger distances from the midline."""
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
PRIOR = ROOT.parent / "monthly_boll_rebalance_20261126"
sys.path.insert(0, str(PRIOR))
import run as replay


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workers", type=int, default=16)
    args = parser.parse_args()

    previous_bands, source = replay.month_bands(refresh=False)
    bars, funding, manifest = replay.load_archive(source)
    bands = previous_bands.copy()
    # Normal Boll(20,2) is two sigma from its SMA. Double those distances.
    half_width = 2 * replay.DEVIATIONS * bands.population_std
    bands["lower"] = bands.sma - half_width
    bands["upper"] = bands.sma + half_width
    assert (bands.lower < bands.sma).all() and (bands.upper > bands.sma).all()
    np.testing.assert_allclose((bands.lower + bands.upper) / 2, bands.sma, rtol=0, atol=1e-9)
    bands.to_csv(ROOT / "monthly_bands.csv", index=False)
    manifest.update(
        runner_sha256=replay.sha256(Path(__file__)),
        monthly_input_directory=str(PRIOR),
        band_formula="SMA(20) +/- 4 * population_std(20) of prior completed UTC monthly closes",
        fixed_baseline_sha256=replay.sha256(PRIOR / "results.json"),
    )
    (ROOT / "data_manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")

    # Reuse the existing audited execution and CSV replay, directing new artifacts here.
    replay.ROOT = ROOT
    replay.BANDS = bands
    replay.WINDOWS["5y"] = bars, funding
    replay.WINDOWS["2y"] = (
        bars.loc[bars.timestamp_ms >= replay.RECENT_START],
        funding.loc[funding.timestamp_ms >= replay.RECENT_START],
    )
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
    baselines = [row for row in json.loads((PRIOR / "results.json").read_text()) if row["style"] != "boll2x"]
    for row in results:
        row["band_formula"] = manifest["band_formula"]
    all_results = baselines + results
    (ROOT / "results.json").write_text(json.dumps(all_results, indent=2, allow_nan=False) + "\n")
    pd.DataFrame([{key: val for key, val in row.items() if key != "config"} for row in all_results]).to_csv(
        ROOT / "results.csv", index=False, float_format="%.12g")
    evidence = dict(scenarios=len(checks), unchanged_baselines=len(baselines),
                    minute_decisions=sum(check["minutes_checked"] for check in checks), checks=checks)
    (ROOT / "audit.json").write_text(json.dumps(evidence, indent=2) + "\n")
    print(f"PASS: {len(checks)} corrected scenarios and {len(baselines)} reused baseline results", flush=True)


if __name__ == "__main__":
    main()
