"""Report the zero-floor replay against the prior Boll variants and fixed benchmark."""
from pathlib import Path
import json
import sys

import pandas as pd

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "monthly_boll_rebalance_20261126"
WIDE = ROOT.parent / "monthly_boll_midline_20261126"
FALLBACK = ROOT.parent / "monthly_boll_fallback_20261126"
sys.path.insert(0, str(SOURCE))
import build_report as report


def add_daily_paths(results, directory):
    for row in results:
        path = directory if row["style"] == "boll2x" else SOURCE
        row["daily_csv"] = path / "outputs" / f"{row['id']}_daily.csv"


def comparison_table(current, wide, fallback):
    lines = [
        "| 窗口 | 策略 | 总收益 | 最大回撤 | 资金费净收入 USDT | 调仓次数 |",
        "|---|---|---:|---:|---:|---:|",
    ]
    for window, label in (("5y", "五年"), ("2y", "原两年")):
        selected = [row for row in report.selected(current + wide + fallback) if row["window"] == window]
        for style in ("fixed", "wide", "fallback", "boll2x", "hold"):
            row = next(record for record in selected if record["style"] == style)
            lines.append(f"| {label} | {report.LABELS[style]} | {row['total_return']:+.2%} | "
                         f"{row['max_drawdown']:.2%} | {row['funding_net']:+,.2f} | {row['rebalance_count']:,} |")
    return "\n".join(lines)


def main():
    results = json.loads((ROOT / "results.json").read_text())
    original = json.loads((SOURCE / "results.json").read_text())
    wide = [row for row in json.loads((WIDE / "results.json").read_text()) if row["style"] == "boll2x"]
    fallback = [row for row in json.loads((FALLBACK / "results.json").read_text()) if row["style"] == "boll2x"]
    order = {row["id"]: index for index, row in enumerate(original)}
    results.sort(key=lambda row: order[row["id"]])
    add_daily_paths(results, ROOT)
    add_daily_paths(wide, WIDE)
    for row in wide:
        row["style"] = "wide"
    for row in fallback:
        row["style"] = "fallback"
    five = [row for row in results if row["window"] == "5y"]
    two = [row for row in results if row["window"] == "2y"]
    bands = pd.read_csv(ROOT / "monthly_bands.csv")
    audit = json.loads((ROOT / "audit.json").read_text())
    report.ROOT = ROOT
    report.LABELS = {**report.LABELS, "boll2x": "宽带下限钳至 0",
                     "wide": "宽带保留负下限", "fallback": "回退标准 Boll"}
    report.COLORS = {**report.COLORS, "wide": "#cb8552"}
    report.plot(five + [row for row in wide if row["window"] == "5y"], bands,
                bound_labels=("下限 max(0, SMA − 4σ)", "上限 SMA + 4σ"))

    month = bands.loc[bands.month == "2024-10"].iloc[0]
    price = 60_643.07
    prior_target = (month.upper - price) / (month.upper - month.unclipped_lower)
    floor_target = (month.upper - price) / (month.upper - month.lower)
    generated = f"""# BTCUSDT 月线 Boll 宽带下限取零

每月 UTC 1 日用过去 20 根已收盘现货月线计算 SMA 和总体标准差 σ。上限始终是 SMA + 4σ，下限是 max(0, SMA − 4σ)。区间内由低向高把目标净 BTC 敞口从 100% 线性映射至 0%，区间之外取相应端点。这个规则下，月线中轨在下限触发取零时对应高于 50% 的目标敞口。

五年窗口覆盖的 {len(bands)} 个月度区间中有 **{int((bands.unclipped_lower < 0).sum())} 个**把下限取零。2024-10 原宽带为 {month.unclipped_lower:,.2f} 至 {month.upper:,.2f} USDT，修正为 0 至原上限。BTC 为 {price:,.2f} 时，目标从 **{prior_target:.2%}** 升至 **{floor_target:.2%}**。2026-02 的宽带下限为正，该月目标映射照原公式。

## 5 个百分点触发、仅空单对冲

{comparison_table(results, wide, fallback)}

五年为 2021-10-02 至 2026-10-02 UTC，原两年为 2024-10-02 至 2026-10-02 UTC，各自从 50 万 USDT 等值现货开始。收益含 Bybit 历史资金费、单边 Taker 0.035% 和 1 bp 滑点。最大回撤按分钟 OHLC 估算。最早 17 根预热月线来自 Binance。

![五年净值、日终回撤和月度上下限](comparison.png)

## 五年各阈值

{report.result_table(five)}

## 原两年各阈值

{report.result_table(two)}

## 复现与核验

执行 `python3 run.py` 后执行 `python3 build_report.py`。{audit['scenarios']} 个取零下限场景通过逐分钟成交及资金费复核，共检查 {audit['minute_decisions']:,} 次分钟决策。{audit['unchanged_baselines']} 个固定区间或持有 BTC 的对照结果取自同一窗口的已验证账本。

[结果 CSV](results.csv) · [逐月上下限](monthly_bands.csv) · [数据校验](data_manifest.json) · [独立审计](audit.json)
"""
    (ROOT / "README.md").write_text(generated)


if __name__ == "__main__":
    main()
