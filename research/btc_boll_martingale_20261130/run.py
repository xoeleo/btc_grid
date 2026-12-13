"""Select on 2021–2025 only, then publish the frozen candidates' holdout results."""

from dataclasses import astuple, dataclass, replace
from hashlib import sha256
from itertools import product
import json
from pathlib import Path

import numpy as np
import pandas as pd

from backtest import (
    ACTION_NAMES, DAILY_COLUMNS, FACTOR_COLUMNS, FILL_COLUMNS, MARKET_COLUMNS, METRICS,
    STARTING_EQUITY, features, replay, sweep,
)

ROOT = Path(__file__).resolve().parent
OUTPUT = ROOT / "outputs"
TRAIN, VALIDATION, HOLDOUT, END = "2021-01-01", "2024-01-01", "2026-01-01", "2026-11-30"
PARAMETERS = ["k4", "k15", "min_w4", "max_w4", "min_w15", "max_w15"]
INF = float("inf")
DISTANCES = (0.75, 1.0, 1.25, 1.5, 1.75, 2.0)
W4 = ((0, INF), (0.0125, INF), (0.020, INF), (0.030, INF), (0, 0.025), (0, 0.040), (0.0125, 0.040))
W15 = ((0, INF), (0.0035, INF), (0.005, INF), (0.008, INF), (0, 0.006), (0, 0.010), (0.0035, 0.010))
DETAIL_CASES = {"joint_selected", "joint_no_width_refit", "only_4h_refit", "selected_no_add"}


@dataclass(frozen=True)
class Rules:
    fee: float = 0.0005
    slip: float = 0.0002
    first: float = 0.02
    multiple: float = 2.0
    layers: int = 4
    spacing: float = 0.70
    target: float = 0.0075
    stop: float = 0.015
    hours: float = 48

    def values(self):
        return astuple(self)


def summarize(values, days):
    frame = pd.DataFrame(values, columns=METRICS)
    frame["cagr"] = np.expm1(np.log1p(frame["return"]) * 365.25 / days)
    frame["win_rate"] = frame.wins.div(frame.rounds.where(frame.rounds > 0))
    return frame


def search_grid():
    joint = [(a, b, *wa, *wb) for a, b, wa, wb in product(DISTANCES, DISTANCES, W4, W15)]
    four = [(a, 0, *wa, 0, INF) for a, wa in product(DISTANCES, W4)]
    fifteen = [(0, b, 0, INF, *wb) for b, wb in product(DISTANCES, W15)]
    return np.array(joint + four + fifteen)


def neighbor_scores(table):
    lookup = {
        params: score for params, score in zip(
            table[PARAMETERS].itertuples(index=False, name=None), table.base_score
        )
    }
    distance_axis = tuple((distance,) for distance in DISTANCES)
    ranges = [distance_axis, distance_axis, W4, W15]
    slices = [slice(0, 1), slice(1, 2), slice(2, 4), slice(4, 6)]
    neighbors = []
    for params, score in lookup.items():
        nearby = [score]
        for i, (segment, axis) in enumerate(zip(slices, ranges)):
            key = params[segment]
            if key not in axis:
                continue
            if (params[0] == 0 and i == 2) or (params[1] == 0 and i == 3):
                continue
            pos = axis.index(key)
            if i < 2:
                alternatives = axis[max(0, pos - 1):pos] + axis[pos + 1:pos + 2]
            else:
                alternatives = [v for v in axis if v != key and (v[0] == key[0] or v[1] == key[1])]
            for value in alternatives:
                neighbor = params[:segment.start] + value + params[segment.stop:]
                if neighbor in lookup:
                    nearby.append(lookup[neighbor])
        neighbors.append(np.median(nearby))
    return neighbors


def calibrate(market, factors, params, idx, cfg):
    table = pd.DataFrame(params, columns=PARAMETERS)
    for name, start, end in [("train", TRAIN, VALIDATION), ("validation", VALIDATION, HOLDOUT)]:
        values = sweep(market, factors, params, cfg, idx(start), idx(end), len(METRICS))
        stats = summarize(values, (pd.Timestamp(end) - pd.Timestamp(start)).days)
        table = table.join(stats.add_prefix(name + "_"))
    table["eligible"] = (table.train_rounds >= 60) & (table.validation_rounds >= 40)
    table["base_score"] = table[["train_sharpe", "validation_sharpe"]].min(axis=1)
    table["neighbor_score"] = neighbor_scores(table)
    table["score"] = 0.75 * table.base_score + 0.25 * table.neighbor_score
    return table.sort_values(["eligible", "score", "validation_rounds"], ascending=False)


def select(table):
    eligible = table[table.eligible]
    joint = (eligible.k4 > 0) & (eligible.k15 > 0)
    no_width = (
        (eligible.min_w4 == 0) & (eligible.max_w4 == INF)
        & (eligible.min_w15 == 0) & (eligible.max_w15 == INF)
    )
    selections = {
        "joint_selected": eligible[joint].iloc[0],
        "joint_no_width_refit": eligible[joint & no_width].iloc[0],
        "only_4h_refit": eligible[eligible.k15 == 0].iloc[0],
        "only_15m_refit": eligible[eligible.k4 == 0].iloc[0],
    }
    return pd.DataFrame(selections).T


def export_detail(name, values, factors, bars, idx, output=OUTPUT):
    metrics, trace, logs = values
    first, last = idx(HOLDOUT), idx(END)
    times = pd.DatetimeIndex(pd.to_datetime(bars.timestamp_ms, unit="ms", utc=True))
    equity = pd.DataFrame(trace, columns=DAILY_COLUMNS, index=times[first:last].shift(1, freq="15min"))
    equity.index.name = "close_utc"
    equity.to_csv(output / f"{name}_equity_15m.csv.gz", compression={"method": "gzip", "mtime": 0})
    daily = equity.resample("D", closed="right", label="left").agg({
        "equity": "last", "gross_exposure": "max", "min_equity_in_bar": "min",
    })
    daily.to_csv(output / f"{name}_equity_daily.csv")
    trades = pd.DataFrame(logs, columns=FILL_COLUMNS)
    for key in ["bar", "basket", "action", "side", "layer"]:
        trades[key] = trades[key].astype("int64")
    trades.insert(0, "bar_open_utc", times[trades.bar])
    trades["action"] = trades.action.map(ACTION_NAMES)
    trades["side"] = trades.side.map({1: "long", -1: "short"})
    entry = trades.action == "entry"
    trades.loc[entry, "signal_close_price"] = bars.close.iloc[trades.loc[entry, "bar"] - 1].to_numpy()
    for column in factors:
        trades.loc[entry, column] = factors[column].iloc[trades.loc[entry, "bar"] - 1].to_numpy()
    trades.to_csv(output / f"{name}_fills.csv", index=False)
    assert np.isclose(metrics[METRICS.index("net_pnl")], trades.basket_net.sum())


def main():
    OUTPUT.mkdir(exist_ok=True)
    data_path = ROOT / "data/bars.csv.gz"
    manifest = json.loads((ROOT / "data/manifest.json").read_text())
    if sha256(data_path.read_bytes()).hexdigest() != manifest["data_sha256"]:
        raise ValueError("Market input hash mismatch")
    bars = pd.read_csv(data_path)
    timestamps = bars.timestamp_ms.to_numpy()

    def idx(date):
        return np.searchsorted(timestamps, pd.Timestamp(date, tz="UTC").value // 10**6)

    all_factors = features(bars)
    factors = np.ascontiguousarray(all_factors[FACTOR_COLUMNS].to_numpy())
    lagged = np.ascontiguousarray(features(bars, lag_15m=True)[FACTOR_COLUMNS].to_numpy())
    assert np.isfinite(factors[idx(TRAIN):]).all()
    market = np.ascontiguousarray(bars[MARKET_COLUMNS].to_numpy())
    rules = Rules()
    table = calibrate(market, factors, search_grid(), idx, rules.values())
    table.to_csv(OUTPUT / "parameter_grid_train_validation.csv", index=False)
    picks = select(table)
    picks.to_csv(OUTPUT / "frozen_selection.csv", index_label="strategy")
    print(picks[[*PARAMETERS, "score", "train_rounds", "validation_rounds"]].to_string(), flush=True)

    chosen = tuple(float(v) for v in picks.loc["joint_selected", PARAMETERS])
    k4, k15, min4, max4, min15, max15 = chosen
    base = (rules, factors)
    cases = {
        name: (tuple(float(v) for v in row[PARAMETERS]), *base)
        for name, row in picks.iterrows()
    }
    cases.update({
        "plain_boll_1x": ((1, 1, 0, INF, 0, INF), *base),
        "selected_remove_width": ((k4, k15, 0, INF, 0, INF), *base),
        "selected_remove_width_4h": ((k4, k15, 0, INF, min15, max15), *base),
        "selected_remove_width_15m": ((k4, k15, min4, max4, 0, INF), *base),
        "selected_distance_1x": ((1, 1, min4, max4, min15, max15), *base),
        "selected_no_add": (chosen, replace(rules, layers=1), factors),
        "selected_flat_layers": (chosen, replace(rules, multiple=1.0), factors),
        "selected_1p5x": (chosen, replace(rules, multiple=1.5), factors),
        "selected_cost_12bp": (chosen, replace(rules, slip=0.0007), factors),
        "selected_target_0p5": (chosen, replace(rules, target=0.005), factors),
        "selected_target_1p0": (chosen, replace(rules, target=0.010), factors),
        "selected_lagged_15m_band": (chosen, rules, lagged),
    })
    rows = []
    periods = [
        ("train", TRAIN, VALIDATION), ("validation", VALIDATION, HOLDOUT),
        ("holdout", HOLDOUT, END), ("full", TRAIN, END),
    ]
    for name, (params, config, feature_set) in cases.items():
        for label, start, end in periods:
            detailed = label == "holdout" and name in DETAIL_CASES
            result = replay(
                market, feature_set, np.asarray(params, dtype=float), config.values(),
                idx(start), idx(end), detailed,
            )
            summary = summarize(result[0][None, :], (pd.Timestamp(end) - pd.Timestamp(start)).days)
            row = {"strategy": name, "period": label, "start_utc": start, "end_exclusive_utc": end}
            row.update(zip(PARAMETERS, params))
            row.update(config.__dict__)
            row.update(summary.iloc[0].to_dict())
            rows.append(row)
            if detailed:
                export_detail(name, result, all_factors, bars, idx)
    pd.DataFrame(rows).to_csv(OUTPUT / "comparison.csv", index=False)
    yearly = []
    for year in range(2021, 2027):
        start, end = f"{year}-01-01", min(f"{year + 1}-01-01", END)
        metrics, _, _ = replay(market, factors, np.asarray(chosen), rules.values(), idx(start), idx(end))
        yearly.append({
            "year": year, "end_exclusive_utc": end,
            **summarize(metrics[None, :], (pd.Timestamp(end) - pd.Timestamp(start)).days).iloc[0].to_dict(),
        })
    pd.DataFrame(yearly).to_csv(OUTPUT / "yearly_fresh_start.csv", index=False)


if __name__ == "__main__":
    main()
