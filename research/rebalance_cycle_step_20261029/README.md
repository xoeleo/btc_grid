# 当前 Rebalance Cycle：1‰、3‰、1% step 离线比较

> 更新：用户要求下单量与step同比例增加。主比较已改为[等比例下单量比较](proportional_comparison.md)：1‰/0.006、3‰/0.018、1%/0.060 BTC，当前Cycle初始仓均0.030 BTC。下文原表是“基础下单量固定0.006”的历史实验，不能据此推断同等仓位密度下的step效果。


冻结时间：2026-10-29 01:43:53 UTC，即北京时间09:43:53。
当前Cycle开始于2026-10-05 01:29:21.783 UTC，初始BUY 0.030 BTC @86961，实际手续费0.9130905 USDT。

## 用户指定剔除

按完整client_order_id剔除，每张仅1条execution：
- 手动SELL 0.028 BTC @84571.5，2026-10-21 15:01:35.810 UTC，fee 0.8288007。
- 异常BUY 0.100 BTC @82824.9，2026-10-22 02:27:52.848 UTC，fee 1.1595486。

原始4325条执行/3841张成交订单，剔除后4323条/3839张订单。剔除只用于离线统计，后续历史成交原样保留。这不是重新生成一份无异常实盘历史；实际后续行为可能受这两笔影响。
实际剔除后虚拟期末净仓0.451 BTC，线上原始净仓0.523 BTC。

## 反事实规则

每格基础数量保持0.006 BTC，初始0.030 BTC不变，仅baseGridSpacing从0.001改为0.003或0.01。保留原生连续成交间距阶梯、0.001 BTC数量步长及carry、0.1 USDT价格步长、每单0.1 BTC上限、15分钟订单超时、0.85重挂系数和生产动态水位控制。保持同一Cycle，不在结束后启动新Cycle。取消手动交易注入和异常买入。

使用生产只读导出的178个.class（native_classes.jar），包含GridStrategyEngine、GridOrderPlanner、InMemoryStrategyLedger、RebalanceWaterExit等，不直接修改或连接实盘下单。冻结SHA-256：a7932f00805be475e8c33ce769594689089b8b671e991153a2f3f9c78caa231e。

行情为Bybit BTCUSDT永续last/mark 1分钟OHLC，34574根连续K线及72条资金费事件。行情仅取快照前已闭合K线，最后不足一分钟用快照已知终点价格连接。首笔注入实际成交价、数量、时间及实际VIP3费率。后续Maker=0.00014、Taker=0.00035，盘口吃单估计滑点1bp。

两种根内路径OLHC/OHLC并行验证，限价穿越即整单成交，撤单/新单即时；不模拟队列、部分成交、网络延迟、运行中重启。实际partial execution会逐笔影响同向streak，重启会清零streak，因此不能准确复刻实际4323条。
资金账户100000 USDT仅为不触发容量限制的模拟账本容器，报告采用绝对USDT金额，不将它视为实际账户资金或收益率；各场景均没有容量拦截。

## 纯网格利润口径

统一使用后买先卖LIFO，将反向成交量与最近未配对成交量匹配，配对利润扣除分摊的双边交易手续费。grid_only列仅保留两腿都为普通grid的配对；初始仓和手动成交产生的配对收益另列（本轮为0）。未配对持仓、资金费、浮盈亏不计入纯网格利润。

配对利润依赖配对规则；这里不是从实盘订单里读取预先存在的固定网格槽位，不能把FIFO/均价已实现盈亏与LIFO配对利润混用。

## 结果

| 指标 | 实际剔除后1‰ | 3‰分钟模拟，OLHC/OHLC范围 | 1%分钟模拟，两路径一致 |
|---|---:|---:|---:|
| 成交订单数 | 3839 | 603–616 | 64 |
| execution记录 | 4323 | 603–616（整单成交假设） | 64（整单成交假设） |
| 买入/卖出记录 | 2174/2149 | 311/292（OHLC），320/296（OLHC） | 36/28 |
| 配对净网格利润USDT | 1051.209059 | 433.318313–436.489188 | 133.634744 |
| 全部交易手续费USDT | 308.259913 | 45.241365–45.927341 | 5.266443 |
| 完成配对BTC量 | 12.972 | 1.828–1.862 | 0.168 |
| 期末净仓BTC | 0.451 | 0.171–0.173 | 0.072 |
| 未配对持仓按快照价计浮盈亏，含剩余入场费USDT | -1541.424372 | -646.863577至-643.552229 | -320.737187 |
| 不含资金费的总盯市盈亏USDT | -490.215313 | -213.545265至-207.063041 | -187.102443 |

结论：只扩大step且基础下单数量不变，3‰下纯网格利润保留实际剔除后约41.2%–41.5%，全部交易手续费减少约85.1%–85.3%；1%下纯网格利润保留约12.7%、手续费减少约98.3%。盯市损失收窄主要来自期末持仓变小，不能归为纯网格收益增加。范围只表示两种根内路径的结果，不是统计置信区间。

## 模型校准与限制

原step0.1%同样离线重放：OLHC/OHLC分别4574/4644笔整单成交，纯网格利润1163.26/1149.48 USDT，期末0.456/0.457 BTC。相对实际剔除后：execution计数高5.8%–7.4%（订单数因partial口径不同误差更大）、纯网格利润高9.3%–10.7%、期末净仓高1.1%–1.3%。因此64次/133.63 USDT应视为本成交模型估计，不是对历史真结果的精确断言，不能把基线10%的偏差当作1%场景的置信区间。

资金费会随假设持仓变化，模拟资金费不能与保留真实资金费的剔除账本直接比较；本报告主结论排除资金费。若查看comparison.csv内marked_pnl_after_funding，只有模拟场景有值，实际剔除后不填。

## 验证和文件

production_snapshot.json为只读账本和参数快照；exclusions.json为两张订单核对；actual_clean_trades.csv为剔除后的完整历史；native_classes_manifest.json记录每个生产类hash；data/manifest.json记录数据连续性与hash；comparison.csv/json保存完整比较。

analyze.py独立用Decimal配对，逐场验证：配对盈亏+未配对浮盈亏=净数量×终点价−净成交金额−交易手续费，并与Java账本核对；verify_results.py核对剔除、行情窗口、首笔、无手动注入、各场景结果和独立复现。

运行：

```bash
python3 actual_clean.py
python3 prepare_data.py
python3 make_replay.py
javac -cp 'native_classes.jar:../../grid-app/target/runtime-dependency/*' -d classes CycleStepReplay.java
java -Xmx512m -cp 'classes:native_classes.jar:../../grid-app/target/runtime-dependency/*' com.btcgrid.app.CycleStepReplay . clean_step1pct_olhc OLHC 0.00014 0.00035 1 0.01 none
python3 analyze.py
python3 verify_results.py
```

Java回放输出目录应为新目录，避免已有water.json控制状态影响旧版本脚本；本次修正版水位状态使用独立/tmp临时文件。
