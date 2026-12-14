"""Report the corrected monthly midline-based Bollinger replay."""
from pathlib import Path
import json
import sys

import pandas as pd

ROOT = Path(__file__).resolve().parent
PRIOR = ROOT.parent / "monthly_boll_rebalance_20261126"
sys.path.insert(0, str(PRIOR))
import build_report as report


def main():
    results = json.loads((ROOT / "results.json").read_text())
    audit = json.loads((ROOT / "audit.json").read_text())
    bands = pd.read_csv(ROOT / "monthly_bands.csv")
    old_order = {r["id"]: i for i, r in enumerate(json.loads((PRIOR / "results.json").read_text()))}
    results.sort(key=lambda r: old_order[r["id"]])
    for row in results:
        directory = ROOT if row["style"] == "boll2x" else PRIOR
        row["daily_csv"] = directory / "outputs" / f"{row['id']}_daily.csv"
    five = [r for r in results if r["window"] == "5y"]
    two = [r for r in results if r["window"] == "2y"]
    report.ROOT = ROOT
    report.LABELS = {**report.LABELS, "boll2x": "月线 Boll 中轨 ± 4σ"}
    report.plot(five, bands, bound_labels=("SMA − 4σ", "SMA + 4σ"))

    feb = bands.loc[bands.month == "2026-02"].iloc[0]
    spot = 70_561.80
    target = (feb.upper - spot) / (feb.upper - feb.lower)
    natural_lower = feb.sma - 2 * feb.population_std
    natural_upper = feb.sma + 2 * feb.population_std
    generated = f"""# BTCUSDT 月线 Boll 中轨扩宽再平衡

## 规则与 2026 年 2 月核对

每月 UTC 1 日使用此前已收盘的 20 根现货月线计算中轨 SMA 和总体标准差 σ。将标准 Boll(20,2) 上下沿到中轨的距离各扩大两倍，得到**下限 SMA − 4σ、上限 SMA + 4σ**。净 BTC 敞口目标由 100% 到 0% 线性映射，越过区间后截断至端点。

2026 年 2 月中轨 {feb.sma:,.2f}，原下沿 {natural_lower:,.2f}，原上沿 {natural_upper:,.2f} USDT。修正后下限 **{feb.lower:,.2f}**，上限 **{feb.upper:,.2f}** USDT，市场价 {spot:,.2f} 时目标 **{target:.2%}**。上一版将下沿绝对价格乘 2，把该月下限抬到 {2 * natural_lower:,.2f} USDT。

按确认公式直接取值，五年有 {int((bands.lower < 0).sum())} 个月下限为负。现货数量固定，起始资金 50 万 USDT，沿用 Bybit 分钟成交、标记价、历史资金费和单边 Taker 0.035%、1 bp 滑点。2020-02 至 2021-06 的 17 根预热现货月线使用 Binance，从 2023-03 起的 Boll 输入全部来自 Bybit。以下回撤按分钟 OHLC 估算。

## 五年比较（2021-10-02 至 2026-10-02，UTC）

{report.result_table(five)}

### 5 点阈值、仅空单对冲的分年收益

{report.annual_table(five)}

![五年净值、回撤和目标区间](comparison.png)

## 原两年窗口（2024-10-02 至 2026-10-02，UTC）

两年场景独立从 50 万 USDT 等值 BTC 开始。

{report.result_table(two)}

{report.aligned_targets(two)}

## 复现与核验

执行 `python3 run.py` 后执行 `python3 build_report.py`。纠正后的 {audit['scenarios']} 个场景重新计算并审计，共核对 {audit['minute_decisions']:,} 次分钟决策。固定区间及持有 BTC 的 {audit['unchanged_baselines']} 个对照直接复用上次已经核验的同窗口结果。

[结果 CSV](results.csv) · [逐月区间](monthly_bands.csv) · [数据校验](data_manifest.json) · [审计](audit.json)
"""
    (ROOT / "README.md").write_text(generated)


if __name__ == "__main__":
    main()
