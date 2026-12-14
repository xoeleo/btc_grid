"""Build the comparison and a standalone figure from the audited CSV exports."""
from pathlib import Path
import json

import matplotlib
matplotlib.use("Agg")
import matplotlib.dates as mdates
import matplotlib.pyplot as plt
from matplotlib import font_manager
from matplotlib.ticker import PercentFormatter
import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
CAPITAL = 500_000
LABELS = {"fixed": "固定 6–20 万", "boll2x": "月线 Boll 上下沿 ×2", "hold": "持有 BTC"}
THRESHOLDS = {"5pp": "5", "2pp": "2", "1pp": "1", "0p5pp": "0.5"}
COLORS = {"fixed": "#4279a0", "boll2x": "#17866d", "hold": "#8c8d98"}


def pc(value, signed=False):
    return f"{value:+.2%}" if signed else f"{value:.2%}"


def daily(result):
    data = pd.read_csv(result.get("daily_csv", ROOT / "outputs" / f"{result['id']}_daily.csv"))
    data["date"] = pd.to_datetime(data.timestamp_ms, unit="ms", utc=True)
    return data


def result_table(results):
    lines = [
        "| 合约口径 | 偏离阈值（百分点） | 价格区间 | 总收益 | 年化 | 最大回撤 | 期末权益 USDT | 资金费净收入 USDT | 手续费 USDT | 调仓次数 |",
        "|---|---:|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in results:
        overlay = "仅空单对冲" if row["overlay"] == "short_only" else "允许合约净多"
        values = [
            "—" if row["style"] == "hold" else overlay,
            THRESHOLDS.get(row["threshold_label"], "—"), LABELS[row["style"]],
            pc(row["total_return"], True), pc(row["cagr"], True), pc(row["max_drawdown"]),
            f"{row['final_equity']:,.2f}", f"{row['funding_net']:+,.2f}",
            f"{row['fees']:,.2f}", f"{row['rebalance_count']:,}",
        ]
        lines.append("| " + " | ".join(values) + " |")
    return "\n".join(lines)


def selected(results):
    return [row for row in results if row["style"] == "hold" or
            (row["threshold_label"] == "5pp" and row["overlay"] == "short_only")]


def aligned_targets(results):
    timelines = {row["style"]: daily(row).assign(
        date=lambda data: (data.date - pd.Timedelta(milliseconds=1)).dt.strftime("%Y-%m-%d")
    ).set_index("date") for row in selected(results) if row["style"] != "hold"}
    lines = ["| UTC 日期 | BTC 日收盘 | 固定版目标 | 动态版目标 |", "|---|---:|---:|---:|"]
    for date in ("2024-10-02", "2024-12-31", "2025-10-05", "2026-02-06", "2026-10-01"):
        fixed, dynamic = (timelines[style].loc[date] for style in ("fixed", "boll2x"))
        lines.append(f"| {date} | {dynamic.spot:,.2f} | {pc(fixed.target_weight)} | {pc(dynamic.target_weight)} |")
    return "\n".join(lines)


def annual_table(results):
    values = {}
    for row in selected(results):
        data = daily(row)
        years = (data.date - pd.Timedelta(milliseconds=1)).dt.year
        closes = data.groupby(years).equity.last()
        starts = closes.shift(fill_value=CAPITAL)
        values[row["style"]] = closes / starts - 1
    lines = ["| 自然年 | 固定 6–20 万 | 月线 Boll ×2 | 持有 BTC |", "|---|---:|---:|---:|"]
    for year, row in pd.DataFrame(values).iterrows():
        year_label = f"{year}（部分）" if year in (2021, 2026) else str(year)
        lines.append(f"| {year_label} | {pc(row['fixed'], True)} | {pc(row['boll2x'], True)} | {pc(row['hold'], True)} |")
    return "\n".join(lines)


def plot(results, bands, bound_labels=("下沿 ×2", "上沿 ×2")):
    for path in font_manager.findSystemFonts():
        if "msyh" in Path(path).stem.lower():
            font_manager.fontManager.addfont(path)
            break
    known_fonts = {entry.name for entry in font_manager.fontManager.ttflist}
    plt.rcParams.update({"font.family": [name for name in ("Microsoft YaHei", "Noto Sans CJK SC")
                                        if name in known_fonts] or ["sans-serif"],
                         "axes.unicode_minus": False})
    fig, axes = plt.subplots(3, 1, figsize=(12, 10), sharex=True, layout="constrained",
                             gridspec_kw={"height_ratios": [1.35, 1, 1.2]})
    equity, drawdown, price = axes
    price_source = None
    for row in selected(results):
        style = row["style"]
        data = daily(row)
        nav = data.equity / CAPITAL
        peak = np.maximum.accumulate(np.r_[1., nav])[1:]
        equity.plot(data.date, nav, color=COLORS[style], label=LABELS[style], linewidth=1.4)
        drawdown.plot(data.date, (nav / peak - 1) * 100, color=COLORS[style], linewidth=1.1)
        if style == "hold":
            price_source = data
    equity.set_title("净值｜5 个百分点触发 · 仅空单对冲", loc="left", pad=9)
    equity.set_ylabel("初始权益 = 1")
    equity.legend(loc="upper left", frameon=False, ncols=3)
    drawdown.set_title("日终权益回撤", loc="left", pad=9)
    drawdown.yaxis.set_major_formatter(PercentFormatter())
    price.set_title("BTC 现货价格与月线动态上下限", loc="left", pad=9)
    price.plot(price_source.date, price_source.spot / 1000, color="#343841", linewidth=1, label="BTC 现货日收盘")
    dates = pd.to_datetime(bands.effective_ms, unit="ms", utc=True).to_list()
    dates[0] = pd.to_datetime(results[0]["start_ms"], unit="ms", utc=True)
    dates.append(price_source.date.iloc[-1])
    for column, label, color in zip(("lower", "upper"), bound_labels, ("#4279a0", "#17866d")):
        boundaries = bands[column].to_list() + [bands[column].iloc[-1]]
        price.step(dates, np.asarray(boundaries) / 1000, where="post", label=label, color=color)
    price.set_ylabel("千 USDT")
    price.legend(loc="upper left", frameon=False, ncols=3)
    for axis in axes:
        axis.grid(axis="y", color="#e7e9ed")
        axis.spines[["right", "top", "left"]].set_visible(False)
        axis.spines["bottom"].set_color("#d1d5db")
    price.xaxis.set_major_locator(mdates.YearLocator())
    price.xaxis.set_major_formatter(mdates.DateFormatter("%Y"))
    price.set_xlim(dates[0], dates[-1])
    fig.savefig(ROOT / "comparison.png", dpi=170, facecolor="white")
    plt.close(fig)


def main():
    results = json.loads((ROOT / "results.json").read_text())
    audit = json.loads((ROOT / "audit.json").read_text())
    manifest = json.loads((ROOT / "data_manifest.json").read_text())
    bands = pd.read_csv(ROOT / "monthly_bands.csv")
    five = [row for row in results if row["window"] == "5y"]
    two = [row for row in results if row["window"] == "2y"]
    plot(five, bands)
    first, last = bands.iloc[0], bands.iloc[-1]
    dynamic = next(row for row in five if row["style"] == "boll2x" and
                   row["overlay"] == "short_only" and row["threshold_label"] == "5pp")
    recent_dynamic = next(row for row in two if row["style"] == "boll2x" and
                          row["overlay"] == "short_only" and row["threshold_label"] == "5pp")
    report = f"""# BTCUSDT 月线 Boll 动态再平衡

## 规则和数据

- 每月 UTC 1 日 00:00，用此前已收盘的 20 根 BTCUSDT 现货月线计算 SMA 与总体标准差。下限为 `2 × (SMA − 2σ)`，上限为 `2 × (SMA + 2σ)`，当月固定上下限。以分钟现货开盘价线性映射目标净 BTC 敞口，低于下限取 100%，高于上限取 0%。
- 上下限按原公式计算。{int((bands.lower < 0).sum())} 个月下限为负，保留公式值。2021-10 上下限为 {first.lower:,.0f} 和 {first.upper:,.0f} USDT，2026-10 为 {last.lower:,.0f} 和 {last.upper:,.0f} USDT。
- 以 50 万 USDT 等值的 BTC 现货起步，现货数量固定。净敞口与目标偏离达到 5、2、1 或 0.5 个百分点时，以 BTCUSDT 永续调回目标。分别模拟仅空单对冲和允许合约净多。
- 沿用原回测的成交及成本模型。Taker 单边 0.035%，不利滑点 1 bp，按当时永续仓位、标记价和 Bybit 历史费率结算资金费，基础借款利率 0。最大回撤为以分钟内 OHLC 路径估算的回撤。
- 2021-10-02 至 2026-10-02（UTC，结束时点不含）共有 {manifest['minute_rows']:,} 根连续 Bybit 分钟线和 {manifest['funding_rows']:,} 条资金费时间点。2020-02 至 2021-06 的 17 根预热收盘价来自 Binance BTCUSDT，2021-07 起使用 Bybit 现货月线，2023-03 起 20 根输入全为 Bybit。60 个重叠月末收盘已和 Bybit 分钟线核对。

## 五年对比

{result_table(five)}

动态区间内，五年开盘目标仓位平均 {pc(dynamic['target_mean'])}，目标为 100% 的分钟占 {pc(dynamic['target_full_pct'])}，目标为 0% 的分钟占 {pc(dynamic['target_zero_pct'])}。

### 5 点阈值、仅空单对冲的分年收益

{annual_table(five)}

![五年净值、日终回撤和目标价格区间](comparison.png)

## 原两年窗口复测

2024-10-02 至 2026-10-02，两年场景独立从 50 万 USDT 等值 BTC 现货起步。动态区间内的开盘目标仓位平均 {pc(recent_dynamic['target_mean'])}，目标为 100% 的分钟占 {pc(recent_dynamic['target_full_pct'])}。

{result_table(two)}

### 两年窗口中的目标仓位变化

{aligned_targets(two)}

## 复现与验证

在本目录执行 `python3 run.py` 后运行 `python3 build_report.py`。审计重新读取成交、资金费和日结 CSV，核对账户等式、每分钟应发生的交易以及资金费时间戳与金额。通过 {audit['scenarios']} 个场景，共核对 {audit['minute_decisions']:,} 次分钟决策，并复现原两年窗口的 {audit['historical_baselines_reproduced']} 组基准。样本内结果采用简化成本和保证金假设。

[结果 CSV](results.csv) · [逐月上下限](monthly_bands.csv) · [月线收盘](monthly_closes.csv) · [数据校验](data_manifest.json) · [独立审计](audit.json)
"""
    (ROOT / "README.md").write_text(report)


if __name__ == "__main__":
    main()
