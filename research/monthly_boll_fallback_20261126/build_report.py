"""Compare the Boll fallback with the previous wide band and fixed benchmarks."""
from pathlib import Path
import json
import sys

import pandas as pd

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "monthly_boll_rebalance_20261126"
WIDE = ROOT.parent / "monthly_boll_midline_20261126"
sys.path.insert(0, str(SOURCE))
import build_report as report


def comparison_table(windows):
    lines = [
        "| 窗口 | 策略 | 总收益 | 最大回撤 | 资金费净收入 USDT | 调仓次数 |",
        "|---|---|---:|---:|---:|---:|",
    ]
    for label, rows in windows:
        for style in ("fixed", "wide", "boll2x", "hold"):
            row = next(r for r in report.selected(rows) if r["style"] == style)
            lines.append(f"| {label} | {report.LABELS[style]} | {row['total_return']:+.2%} | "
                         f"{row['max_drawdown']:.2%} | {row['funding_net']:+,.2f} | {row['rebalance_count']:,} |")
    return "\n".join(lines)


def main():
    results = json.loads((ROOT / "results.json").read_text())
    prior = json.loads((WIDE / "results.json").read_text())
    audit = json.loads((ROOT / "audit.json").read_text())
    bands = pd.read_csv(ROOT / "monthly_bands.csv")
    order = {row["id"]: i for i, row in enumerate(json.loads((SOURCE / "results.json").read_text()))}
    results.sort(key=lambda row: order[row["id"]])
    for row in results:
        directory = ROOT if row["style"] == "boll2x" else SOURCE
        row["daily_csv"] = directory / "outputs" / f"{row['id']}_daily.csv"
    wide = [dict(row, style="wide", daily_csv=WIDE / "outputs" / f"{row['id']}_daily.csv")
            for row in prior if row["style"] == "boll2x"]
    five = [row for row in results if row["window"] == "5y"]
    two = [row for row in results if row["window"] == "2y"]
    five_compare = five + [row for row in wide if row["window"] == "5y"]
    two_compare = two + [row for row in wide if row["window"] == "2y"]
    report.ROOT = ROOT
    report.LABELS = {**report.LABELS, "boll2x": "负下限回退至标准 Boll", "wide": "月线 Boll 中轨 ± 4σ"}
    report.COLORS = {**report.COLORS, "wide": "#cb8552"}
    report.plot(five_compare, bands, bound_labels=("实际下限", "实际上限"))

    negative = "、".join(bands.loc[bands.lower < 0, "month"])
    recent = bands[bands.month >= "2024-10"]
    oct24 = bands.loc[bands.month == "2024-10"].iloc[0]
    feb = bands.loc[bands.month == "2026-02"].iloc[0]
    feb_target = (feb.upper - 70_561.80) / (feb.upper - feb.lower)
    generated = f"""# BTCUSDT 月线 Boll 负下限回退

每月 UTC 1 日，用过去 20 根已收盘现货月线计算 SMA 与总体标准差 σ。先取中轨 ±4σ。如果下限小于零，当月上下限一起改用标准 Boll(20,2) 的中轨 ±2σ。仓位仍在实际区间内线性映射，低于下限取 100%，高于上限取 0%。

五年覆盖的 {len(bands)} 个月度区间有 **{int(bands.fallback.sum())} 个**触发回退，原两年窗口覆盖的 {len(recent)} 个区间有 **{int(recent.fallback.sum())} 个**。回退后仍有 **{int((bands.lower < 0).sum())} 个月**下限小于零（{negative}），保留标准 Boll 的计算值。

2024 年 10 月，扩宽区间下限为 {oct24.wide_lower:,.2f} USDT，回退后使用 **{oct24.lower:,.2f}–{oct24.upper:,.2f} USDT**。2026 年 2 月宽带下限为正，仍使用 **{feb.lower:,.2f}–{feb.upper:,.2f} USDT**，70,561.80 USDT 对应的目标仍为 **{feb_target:.2%}**。

## 5 点偏离触发、仅空单对冲

{comparison_table((("五年", five_compare), ("原两年", two_compare)))}

五年窗口为 2021-10-02 至 2026-10-02 UTC，原两年窗口为 2024-10-02 至 2026-10-02 UTC。各自从 50 万 USDT 等值现货开始。沿用 Bybit 的分钟报价、标记价和历史资金费，交易成本包括单边 Taker 0.035% 和 1 bp 滑点。最早 17 根预热月线来自 Binance。最大回撤为分钟 OHLC 估算值。

![五年净值、日终回撤和价格区间](comparison.png)

## 五年各阈值

{report.result_table(five)}

## 原两年各阈值

{report.result_table(two)}

## 复现与核验

执行 `python3 run.py` 后执行 `python3 build_report.py`。完成 {audit['scenarios']} 个回退版场景的逐分钟成交及资金费复核，共检查 {audit['minute_decisions']:,} 次分钟决策。固定区间及持有 BTC 的 {audit['unchanged_baselines']} 个结果复用同一窗口的已核验账本。

[结果 CSV](results.csv) · [逐月上下限](monthly_bands.csv) · [数据校验](data_manifest.json) · [审计](audit.json)
"""
    (ROOT / "README.md").write_text(generated)


if __name__ == "__main__":
    main()
