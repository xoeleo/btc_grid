"""Reconcile the exported holdout ledger against market data and rule arithmetic."""

from itertools import groupby
import json
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
OUT = ROOT / "outputs"
CASES = ("joint_selected", "joint_no_width_refit", "only_4h_refit", "selected_no_add")


def near(actual, expected):
    np.testing.assert_allclose(actual, expected, rtol=2e-10, atol=1e-8)


def check_case(name, bar_data, stat, output=OUT):
    fills = pd.read_csv(output / f"{name}_fills.csv")
    trace = pd.read_csv(output / f"{name}_equity_15m.csv.gz")
    ts = bar_data.timestamp_ms.to_numpy()
    market = {key: bar_data[key].to_numpy() for key in bar_data.columns}
    cash = 100_000.0
    qty = notional = 0.0
    side = 0
    basket = entries = 0
    fees = funding_cash = 0.0
    mark_equity = []
    fill_groups = iter(groupby(fills.itertuples(index=False), key=lambda item: item.bar))
    next_group = next(fill_groups, None)
    first = np.searchsorted(ts, pd.Timestamp(stat.start_utc, tz="UTC").value // 10**6)
    end = np.searchsorted(ts, pd.Timestamp(stat.end_exclusive_utc, tz="UTC").value // 10**6)
    sample = None

    for i in range(first, end):
        if next_group is not None and i == next_group[0]:
            for item in next_group[1]:
                assert pd.Timestamp(item.bar_open_utc).value // 10**6 == ts[i]
                direction = 1 if item.side == "long" else -1
                is_open_fill = item.action in ("entry", "add")
                if item.action == "entry":
                    assert qty == 0
                    basket += 1
                    side = direction
                    principal = cash
                    entry_bar = i
                    layers = 0
                    current = market["close"][i - 1]
                    boundary = (i // 16) * 16
                    check = {}
                    for period, closes, threshold, low, high in [
                        ("4h", market["close"][boundary - 1 - np.arange(19, -1, -1)*16],
                         stat.k4, stat.min_w4, stat.max_w4),
                        ("15m", market["close"][i-20:i], stat.k15, stat.min_w15, stat.max_w15),
                    ]:
                        mid, half = closes.mean(), closes.std(ddof=0) * 2
                        distance, width = (current - mid) / half, half / current
                        np.testing.assert_allclose(
                            [getattr(item, f"{key}_{period}") for key in ("mid", "half")],
                            [mid, half], rtol=0, atol=0.00001,
                        )
                        near([getattr(item, f"{key}_{period}") for key in ("distance", "width")],
                             [distance, width])
                        assert low <= width <= high
                        assert threshold == 0 or side * distance <= -threshold
                        check[period] = {
                            "lower": mid - half, "mid": mid, "upper": mid + half,
                            "distance": distance, "half_width_pct": width * 100,
                        }
                    step = max(0.006, stat.spacing * item.width_4h)
                    entries += 1
                    if sample is None:
                        sample = {"signal_close_utc": item.bar_open_utc, "signal_close": current,
                                  "next_open_fill": item.price, "side": item.side, **check}

                assert item.basket == basket and direction == side and qty >= 0
                if is_open_fill:
                    assert item.layer == layers + 1 and item.layer <= stat.layers
                    if item.action == "add":
                        assert side * (market["close"][i-1] / last_fill - 1) <= -step
                    near(item.price, market["open"][i] * (1 + side * stat.slip))
                    near(item.qty * item.price, principal * stat["first"] * stat.multiple**layers)
                    near(item.fee, item.qty * item.price * stat.fee)
                    layers += 1
                    last_fill = item.price
                    qty += item.qty
                    notional += item.qty * item.price
                    cash -= item.fee
                    near(item.avg_price, notional / qty)
                elif item.action == "funding":
                    near(item.qty, qty)
                    near(item.price, market["funding_mark"][i])
                    near(item.funding_cash, -side * qty * item.price * market["funding_rate"][i])
                    cash += item.funding_cash
                else:
                    avg = notional / qty
                    near([item.qty, item.avg_price, item.close_pnl], [qty, avg, side*qty*(item.price-avg)])
                    near(item.fee, item.qty*item.price*stat.fee)
                    cash += item.close_pnl - item.fee
                    near(item.basket_net, cash - principal)
                    reference = item.price / (1 - side * stat.slip)
                    if item.action == "stop":
                        near(cash, principal * (1 - stat.stop))
                        assert market["low"][i] - 1e-8 <= reference <= market["high"][i] + 1e-8
                    elif item.action == "end":
                        assert i == end - 1
                        near(reference, market["close"][i])
                    else:
                        near(reference, market["open"][i])
                        if item.action == "gap_stop":
                            assert cash <= principal * (1 - stat.stop) + 1e-8
                        if item.action == "target":
                            assert side * (market["close"][i-1] / avg - 1) >= stat.target
                        if item.action == "time":
                            assert (i - entry_bar) / 4 >= stat.hours
                    qty = notional = 0.0
                    side = 0
                fees += item.fee
                funding_cash += item.funding_cash
                near(cash, item.cash_equity)
            next_group = next(fill_groups, None)
        value = cash + side * (qty * market["mark_close"][i] - notional)
        mark_equity.append(value)

    assert next_group is None and qty == 0
    near(mark_equity, trace.equity)
    near(cash - 100_000.0, stat.net_pnl)
    near([entries, fees, funding_cash], [stat.rounds, stat.fees, stat.funding])
    curve = np.r_[100_000.0, np.asarray(mark_equity)]
    near(np.max(1 - curve / np.maximum.accumulate(curve)), stat.max_dd)
    return {"fills_and_funding": len(fills), "baskets": entries, "equity_bars": len(trace),
            "reconciled_pnl_usdt": cash - 100_000.0, "first_signal": sample}


def main():
    bars = pd.read_csv(ROOT / "data/bars.csv.gz")
    comparison = pd.read_csv(OUT / "comparison.csv")
    results = {}
    for name in CASES:
        row = comparison[(comparison.strategy == name) & (comparison.period == "holdout")].iloc[0]
        results[name] = check_case(name, bars, row)
    (OUT / "audit.json").write_text(json.dumps(results, indent=2) + "\n")
    print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()
