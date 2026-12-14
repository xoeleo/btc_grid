"""Summarize the EMA-quantile allocation backtest and comparable baselines."""
from pathlib import Path
import json
import sys

import pandas as pd

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "monthly_boll_rebalance_20261126"
REFERENCE = ROOT.parent / "monthly_boll_asymmetric_20261126"
FLOOR = ROOT.parent / "monthly_boll_zero_floor_20261126"
sys.path.insert(0, str(SOURCE))
import build_report as report


def variant(directory, style):
    details = json.loads((directory / "results.json").read_text())
    return [dict(row, style=style, daily_csv=directory / "outputs" / f"{row['id']}_daily.csv")
            for row in details if row["style"] == "boll2x"]


def comparison_table(rows):
    lines = [
        "| 窗口 | 策略 | 总收益 | 复合年化 | 最大回撤 | 资金费净收入 USDT | 调仓次数 | 目标 0% 时间 | 目标 100% 时间 |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    selected = report.selected(rows)
    for window, label in (("5y", "五年"), ("2y", "原两年")):
        for style in ("fixed", "symmetric", "boll", "boll2x", "hold"):
            row = next(item for item in selected if item["window"] == window and item["style"] == style)
            zero = f"{row['target_zero_pct']:.2%}" if "target_zero_pct" in row else "—"
            full = f"{row['target_full_pct']:.2%}" if "target_full_pct" in row else "—"
            lines.append(
                f"| {label} | {report.LABELS[style]} | {row['total_return']:+.2%} | {row['cagr']:+.2%} | "
                f"{row['max_drawdown']:.2%} | {row['funding_net']:+,.2f} | {row['rebalance_count']:,} | {zero} | {full} |"
            )
    return "\n".join(lines)


def main():
    results = json.loads((ROOT / "results.json").read_text())
    order = {row["id"]: i for i, row in enumerate(json.loads((SOURCE / "results.json").read_text()))}
    results.sort(key=lambda row: order[row["id"]])
    for row in results:
        directory = ROOT if row["style"] == "boll2x" else SOURCE
        row["daily_csv"] = directory / "outputs" / f"{row['id']}_daily.csv"
    boll = variant(REFERENCE, "boll")
    symmetric = variant(FLOOR, "symmetric")
    bands = pd.read_csv(ROOT / "monthly_bands.csv")
    audit = json.loads((ROOT / "audit.json").read_text())
    manifest = json.loads((ROOT / "data_manifest.json").read_text())
    five = [row for row in results if row["window"] == "5y"]
    two = [row for row in results if row["window"] == "2y"]
    report.ROOT = ROOT
    report.LABELS = {**report.LABELS, "boll2x": "EMA200 历史分位数",
                     "boll": "Boll 上 +4σ、下 −2σ", "symmetric": "Boll ±4σ，下限取零"}
    report.COLORS = {**report.COLORS, "boll": "#cb8552"}
    report.plot(five + [row for row in boll if row["window"] == "5y"], bands,
                bound_labels=("EMA200 × exp(Q10)", "EMA200 × exp(Q90)"))

    feb = bands.loc[bands.month == "2026-02"].iloc[0]
    target = min(1., max(0., (feb.upper - 70_561.80) / (feb.upper - feb.lower)))
    five_dynamic = next(row for row in five if row["style"] == "boll2x" and row["overlay"] == "short_only"
                        and row["threshold_label"] == "5pp")
    two_dynamic = next(row for row in two if row["style"] == "boll2x" and row["overlay"] == "short_only"
                       and row["threshold_label"] == "5pp")
    generated = f"""# BTCUSDT EMA200 与历史分位数再平衡

## 规则与数据

每天用已收盘 BTCUSDT 现货日线更新 200 日 EMA。计算过去 730 个已收盘交易日各自的 `log(收盘价 / 当日 EMA200)`，取经验第 10、90 分位。每月 UTC 1 日以最新已知 EMA200 为锚，上下限为 `EMA200 × exp(Q10)` 与 `EMA200 × exp(Q90)`，当月固定。沿用原来的线性目标映射和分钟开盘调仓。分位数描述过去相对趋势的位置，未估计未来价格路径的覆盖概率。

2026 年 2 月 EMA 锚为 {feb.anchor:,.2f} USDT，区间是 **{feb.lower:,.2f}–{feb.upper:,.2f}**。BTC 为 70,561.80 USDT 时，目标净敞口为 **{target:.2%}**。五年分钟开盘目标平均 **{five_dynamic['target_mean']:.2%}**，原两年平均 **{two_dynamic['target_mean']:.2%}**。

日线从 2018-01-01 开始预热。Bybit 最早日线为 2021-07-05，之前的 {manifest['source_rows']['Binance daily']:,} 根收盘价用 Binance BTCUSDT 补齐，之后均使用 Bybit。五年窗口的成交与资金费全部使用同一份经校验的 Bybit 档案。回测窗为 2021-10-02 至 2026-10-02 UTC 和 2024-10-02 至 2026-10-02 UTC，各自从 50 万 USDT 等值现货开始。

## 5 个百分点触发、仅空单对冲

{comparison_table(results + boll + symmetric)}

年化按期末净权益计算复合收益率。计入 Bybit 历史资金费、单边 Taker 0.035% 和 1 bp 滑点。最大回撤使用分钟 OHLC 估算。目标为 0% 或 100% 的占比按分钟开盘统计。

![五年净值、日终回撤和 EMA 分位数区间](comparison.png)

## 五年各阈值

{report.result_table(five)}

## 原两年各阈值

{report.result_table(two)}

## 复现与核验

执行 `python3 run.py` 后执行 `python3 build_report.py`。{audit['scenarios']} 个新场景通过逐分钟成交与资金费复核，共检查 {audit['minute_decisions']:,} 次分钟决策。{audit['unchanged_baselines']} 个固定区间或持有 BTC 的结果来自同一窗口的已核验账本。61 次月度更新都核验了日线收盘时间和分位数。

[结果 CSV](results.csv) · [逐月上下限](monthly_bands.csv) · [日线与 EMA 输入](daily_inputs.csv) · [数据校验](data_manifest.json) · [审计](audit.json)
"""
    (ROOT / "README.md").write_text(generated)


if __name__ == "__main__":
    main()
