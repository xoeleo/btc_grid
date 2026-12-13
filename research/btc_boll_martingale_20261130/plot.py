"""Render the holdout equity and the selected model's yearly performance."""

from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.dates as mdates
import matplotlib.pyplot as plt
from matplotlib.ticker import PercentFormatter
import pandas as pd

OUT = Path(__file__).resolve().parent / "outputs"


def main():
    cases = [
        ("joint_selected", "4h + 15m, 2x layers", "#bd4c3e", 2.5),
        ("only_4h_refit", "4h only, 2x layers", "#2b6485", 1.9),
        ("joint_no_width_refit", "4h + 15m, no width filter", "#947648", 1.5),
        ("selected_no_add", "4h + 15m, first layer only", "#14836e", 1.8),
    ]
    fig, (equity_ax, year_ax) = plt.subplots(
        2, 1, figsize=(10.6, 8), height_ratios=(1.7, 1), layout="constrained",
        facecolor="#f7f8fa",
    )
    fig.suptitle("BTCUSDT perpetual  |  Bollinger martingale backtest", x=0.03, ha="left",
                 color="#1c2a38", fontsize=17, fontweight="bold")

    for name, label, color, weight in cases:
        curve = pd.read_csv(OUT / f"{name}_equity_daily.csv")
        x = pd.to_datetime(curve.close_utc, utc=True) + pd.Timedelta(days=1)
        y = curve.equity / 100_000 - 1
        equity_ax.plot(x, y, label=label, color=color, lw=weight)
    trades = pd.read_csv(OUT / "joint_selected_fills.csv")
    stop = trades.action.isin(["stop", "gap_stop"])
    stop_x = pd.to_datetime(trades.loc[stop, "bar_open_utc"], utc=True)
    equity_ax.scatter(stop_x, trades.loc[stop, "cash_equity"] / 100_000 - 1,
                      marker="x", c="#bd4c3e", s=42, label="4h + 15m basket stop", zorder=5)
    equity_ax.set_title("2026 holdout  |  cumulative net return by UTC day", loc="left", pad=8)
    equity_ax.legend(loc="lower left", frameon=False, ncols=2, fontsize=9)
    equity_ax.xaxis.set_major_locator(mdates.MonthLocator(interval=2))
    equity_ax.xaxis.set_major_formatter(mdates.DateFormatter("%b"))

    yearly = pd.read_csv(OUT / "yearly_fresh_start.csv")
    bars = year_ax.bar(
        [str(y) for y in yearly.year], yearly["return"],
        color=["#14836e" if r >= 0 else "#bd4c3e" for r in yearly["return"]], width=0.55,
    )
    year_ax.bar_label(bars, labels=[f"{value:+.2%}" for value in yearly["return"]], padding=4)
    year_ax.set_ylim(-0.066, 0.035)
    year_ax.set_title("Selected 4h + 15m parameters  |  independent yearly runs", loc="left", pad=8)
    year_ax.set_xlabel("2026 ends Nov 29 UTC. Returns include trading fees, slippage and funding.",
                       loc="left", labelpad=10, fontsize=9, color="#526170")
    for ax in (equity_ax, year_ax):
        ax.yaxis.set_major_formatter(PercentFormatter(xmax=1, decimals=0))
        ax.axhline(0, color="#667789", lw=0.9)
        ax.grid(axis="y", color="#e1e5e9", linewidth=0.7)
        ax.set_axisbelow(True)
        ax.tick_params(length=0, pad=6, colors="#435363")
        ax.spines[["top", "right", "bottom", "left"]].set_visible(False)

    fig.savefig(OUT / "btc_boll_martingale.png", dpi=160)
    plt.close(fig)


if __name__ == "__main__":
    main()
