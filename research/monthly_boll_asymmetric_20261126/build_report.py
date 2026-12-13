"""Compare asymmetric and symmetric monthly Bollinger price bands."""
from pathlib import Path
import json
import sys

import pandas as pd

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "monthly_boll_rebalance_20261126"
PREVIOUS = ROOT.parent / "monthly_boll_zero_floor_20261126"
sys.path.insert(0, str(SOURCE))
import build_report as report


def comparison_table(rows):
    lines = [
        "| 窗口 | 策略 | 总收益 | 年化收益 | 最大回撤 | 资金费净收入 USDT | 调仓次数 |",
        "|---|---|---:|---:|---:|---:|---:|",
    ]
    selected = report.selected(rows)
    for window, label in (("5y", "五年"), ("2y", "原两年")):
        for style in ("fixed", "symmetric", "boll2x", "hold"):
            row = next(r for r in selected if r["window"] == window and r["style"] == style)
            lines.append(f"| {label} | {report.LABELS[style]} | {row['total_return']:+.2%} | "
                         f"{row['cagr']:+.2%} | {row['max_drawdown']:.2%} | "
                         f"{row['funding_net']:+,.2f} | {row['rebalance_count']:,} |")
    return "\n".join(lines)


def main():
    results = json.loads((ROOT / "results.json").read_text())
    prior = json.loads((PREVIOUS / "results.json").read_text())
    original = json.loads((SOURCE / "results.json").read_text())
    order = {row["id"]: index for index, row in enumerate(original)}
    results.sort(key=lambda row: order[row["id"]])
    for row in results:
        directory = ROOT if row["style"] == "boll2x" else SOURCE
        row["daily_csv"] = directory / "outputs" / f"{row['id']}_daily.csv"
    symmetric = [
        dict(row, style="symmetric", daily_csv=PREVIOUS / "outputs" / f"{row['id']}_daily.csv")
        for row in prior if row["style"] == "boll2x"
    ]
    five = [row for row in results if row["window"] == "5y"]
    two = [row for row in results if row["window"] == "2y"]
    bands = pd.read_csv(ROOT / "monthly_bands.csv")
    audit = json.loads((ROOT / "audit.json").read_text())
    report.ROOT = ROOT
    report.LABELS = {**report.LABELS, "boll2x": "上方 +4σ、下方 −2σ",
                     "symmetric": "中轨 ±4σ，下限取零"}
    report.COLORS = {**report.COLORS, "symmetric": "#cb8552"}
    report.plot(five + [row for row in symmetric if row["window"] == "5y"], bands,
                bound_labels=("下限 max(0, SMA − 2σ)", "上限 SMA + 4σ"))

    feb = bands.loc[bands.month == "2026-02"].iloc[0]
    target = (feb.upper - 70_561.80) / (feb.upper - feb.lower)
    generated = f"""# BTCUSDT 月线 Boll 上沿扩两倍、下沿用标准带

每月 UTC 1 日用此前 20 根已收盘现货月线计算中轨 SMA 和总体标准差 σ。上限用 SMA + 4σ，下限用标准 Boll(20,2) 下沿 SMA − 2σ，并沿用负下限取 0 的规则。区间内的目标净 BTC 敞口从 100% 至 0% 线性变化。

五年窗口内有 **{int((bands.unclipped_lower < 0).sum())} 个**月度区间触发下限取零。2026 年 2 月使用 **{feb.lower:,.2f}–{feb.upper:,.2f} USDT**，70,561.80 USDT 对应的目标敞口为 **{target:.2%}**。

## 5 个百分点触发、仅空单对冲

{comparison_table(results + symmetric)}

五年为 2021-10-02 至 2026-10-02 UTC，原两年为 2024-10-02 至 2026-10-02 UTC，各自从 50 万 USDT 等值现货开始。年化为期末净权益对起始本金的复合年化收益率。收益含 Bybit 历史资金费、单边 Taker 0.035% 和 1 bp 滑点。最大回撤按分钟 OHLC 估算。最早 17 根预热月线来自 Binance。

![五年净值、日终回撤和月度上下限](comparison.png)

## 五年各阈值

{report.result_table(five)}

## 原两年各阈值

{report.result_table(two)}

## 复现与核验

执行 `python3 run.py` 后执行 `python3 build_report.py`。{audit['scenarios']} 个新场景通过逐分钟成交及资金费复核，共检查 {audit['minute_decisions']:,} 次分钟决策。{audit['unchanged_baselines']} 个固定区间或持有 BTC 的对照结果来自同一窗口的已验证模拟账本。

[结果 CSV](results.csv) · [逐月上下限](monthly_bands.csv) · [数据校验](data_manifest.json) · [独立审计](audit.json)
"""
    (ROOT / "README.md").write_text(generated)


if __name__ == "__main__":
    main()
