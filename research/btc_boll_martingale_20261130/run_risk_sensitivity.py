"""Replay the frozen dual-timeframe signal with smaller positions and wider stops."""

from argparse import ArgumentParser
from dataclasses import replace
from hashlib import sha256
from itertools import product
import json

import numpy as np
import pandas as pd

from audit import check_case
from backtest import FACTOR_COLUMNS, MARKET_COLUMNS, features, replay
from run import END, HOLDOUT, OUTPUT, PARAMETERS, ROOT, TRAIN, VALIDATION, Rules, export_detail, summarize

OUT = OUTPUT / "risk_sensitivity"
SIZING = {
    "double_30pct": (0.02, 2.0),
    "double_15pct": (0.01, 2.0),
    "double_11p25pct": (0.0075, 2.0),
    "grow1p5_15pct": (0.15 / sum(1.5**i for i in range(4)), 1.5),
    "grow1p5_8p125pct": (0.01, 1.5),
}
STOPS = (0.015, 0.02, 0.025, 0.03)
PERIODS = [
    ("train", TRAIN, VALIDATION), ("validation", VALIDATION, HOLDOUT),
    ("holdout", HOLDOUT, END), ("full", TRAIN, END),
]
STOP_ACTIONS = ("stop", "gap_stop")
BASELINE = "double_30pct_stop150bp"


def episode_details(name, output):
    fills = pd.read_csv(output / f"{name}_fills.csv")
    equity = pd.read_csv(output / f"{name}_equity_15m.csv.gz").min_equity_in_bar.to_numpy()
    first_bar = pd.Timestamp(HOLDOUT, tz="UTC")
    positions = []
    for basket, events in fills.groupby("basket"):
        entry, exit_fill = events.iloc[0], events.iloc[-1]
        principal = entry.cash_equity + entry.fee
        start = (pd.Timestamp(entry.bar_open_utc) - first_bar) // pd.Timedelta(minutes=15)
        stop = (pd.Timestamp(exit_fill.bar_open_utc) - first_bar) // pd.Timedelta(minutes=15)
        positions.append({
            "entry_utc": entry.bar_open_utc, "side": entry.side, "basket": basket,
            "exit_bar_open_utc": exit_fill.bar_open_utc, "exit_action": exit_fill.action,
            "exit_layers": exit_fill.layer, "entry_price": entry.price, "exit_price": exit_fill.price,
            "net_pnl": exit_fill.basket_net, "net_return_on_entry_equity": exit_fill.basket_net / principal,
            "worst_intrabar_return_on_entry_equity": equity[start:stop + 1].min() / principal - 1,
        })
    return pd.DataFrame(positions)


def compare_episodes(variants, output):
    episodes = episode_details(BASELINE, OUT)
    original_stops = episodes.loc[
        episodes.exit_action.isin(STOP_ACTIONS) & (episodes.exit_layers == 4),
        ["entry_utc", "side", "basket"],
    ].rename(columns={"basket": "baseline_basket"})
    assert len(original_stops) == 4
    comparisons = []
    for name in variants:
        data = original_stops.merge(
            episode_details(name, output), on=["entry_utc", "side"], how="left", validate="one_to_one"
        )
        data.insert(0, "strategy", name)
        comparisons.append(data)
    return pd.concat(comparisons, ignore_index=True)


def main(no_timeout=False):
    output = OUTPUT / "risk_no_timeout" if no_timeout else OUT
    output.mkdir(parents=True, exist_ok=True)
    defaults = replace(Rules(), hours=float("inf")) if no_timeout else Rules()
    path = ROOT / "data/bars.csv.gz"
    manifest = json.loads((ROOT / "data/manifest.json").read_text())
    if sha256(path.read_bytes()).hexdigest() != manifest["data_sha256"]:
        raise ValueError("Market input hash mismatch")
    bars = pd.read_csv(path)
    timestamps = bars.timestamp_ms.to_numpy()

    def idx(date):
        return np.searchsorted(timestamps, pd.Timestamp(date, tz="UTC").value // 10**6)

    market = np.ascontiguousarray(bars[MARKET_COLUMNS].to_numpy())
    all_factors = features(bars)
    factors = np.ascontiguousarray(all_factors[FACTOR_COLUMNS].to_numpy())
    choices = pd.read_csv(OUTPUT / "frozen_selection.csv").set_index("strategy")
    params = choices.loc["joint_selected", PARAMETERS].to_numpy(dtype=float)
    results = []
    audits = {}
    for (label, (first, multiple)), stop_risk in product(SIZING.items(), STOPS):
        rules = replace(defaults, first=first, multiple=multiple, stop=stop_risk)
        name = f"{label}_stop{round(stop_risk * 10000)}bp"
        layers = tuple(first * multiple**i for i in range(rules.layers))
        for period, start, end in PERIODS:
            detailed = period == "holdout"
            result = replay(market, factors, params, rules.values(), idx(start), idx(end), detailed)
            stats = summarize(result[0][None, :], (pd.Timestamp(end) - pd.Timestamp(start)).days)
            row = {
                "strategy": name, "period": period, "sizing": label, "start_utc": start,
                "end_exclusive_utc": end, "nominal_cap": sum(layers),
                **{f"layer_{i}": amount for i, amount in enumerate(layers, 1)},
                **dict(zip(PARAMETERS, params)), **rules.__dict__, **stats.iloc[0].to_dict(),
            }
            results.append(row)
            if detailed:
                export_detail(name, result, all_factors, bars, idx, output=output)
                audits[name] = check_case(name, bars, pd.Series(row), output=output)

    table = pd.DataFrame(results)
    if not no_timeout:
        original = pd.read_csv(OUTPUT / "comparison.csv")
        original = original[original.strategy == "joint_selected"].set_index("period")
        baseline = table[table.strategy == BASELINE].set_index("period")
        for name in ("return", "cagr", "max_dd", "intrabar_dd", "rounds", "stops", "net_pnl"):
            np.testing.assert_allclose(baseline[name], original[name], rtol=1e-9, atol=1e-10)
    table.to_csv(output / "comparison.csv", index=False)
    episodes = compare_episodes(audits, output)
    episodes.to_csv(output / "original_four_episodes.csv", index=False)
    (output / "audit.json").write_text(json.dumps(audits, indent=2) + "\n")
    print(f"Replayed {len(audits)} variants across {len(PERIODS)} periods. Ledgers reconcile.")


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--no-timeout", action="store_true", help="Disable the 48-hour time exit")
    main(no_timeout=parser.parse_args().no_timeout)
