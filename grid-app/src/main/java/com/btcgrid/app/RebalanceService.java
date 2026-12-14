package com.btcgrid.app;

import com.btcgrid.bybit.adapter.BybitAccountGateway;
import com.btcgrid.bybit.adapter.BybitSdkMarketDataGateway;
import com.btcgrid.bybit.adapter.BybitTradeGateway;
import com.btcgrid.common.config.EntryDirection;
import com.btcgrid.common.config.GridStrategyConfig;
import com.btcgrid.common.model.BandZone;
import com.btcgrid.common.model.AccountAssetSnapshot;
import com.btcgrid.common.model.FillEvent;
import com.btcgrid.common.model.GridState;
import com.btcgrid.common.model.InventoryMode;
import com.btcgrid.common.model.InstrumentSpec;
import com.btcgrid.common.model.MarketSnapshot;
import com.btcgrid.common.model.OrderIntent;
import com.btcgrid.common.model.OrderStatus;
import com.btcgrid.common.model.ProductCategory;
import com.btcgrid.common.model.StrategyCommand;
import com.btcgrid.common.model.TradeSide;
import com.btcgrid.common.model.WorkingOrder;
import com.btcgrid.ledger.model.StrategyLedgerSnapshot;
import com.btcgrid.ledger.service.InMemoryStrategyLedger;
import com.btcgrid.ledger.service.StrategyLedger;
import com.btcgrid.strategy.model.ActiveOrderPair;
import com.btcgrid.strategy.model.StrategyRuntimeState;
import com.btcgrid.strategy.service.ClientOrderIdFactory;
import com.btcgrid.strategy.service.GridOrderPlanner;
import com.btcgrid.strategy.service.GridStrategyEngine;
import com.btcgrid.strategy.service.GridTriggerEvaluator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

public class RebalanceService {

    public static final String CLIENT_ORDER_PREFIX = "RBAL_";
    private static final BigDecimal ABNORMAL_ASSET_CHANGE_THRESHOLD = new BigDecimal("0.20");
    private static final BigDecimal MIN_COMPARE_VALUE = new BigDecimal("0.00000001");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final RebalanceSettings settings;
    private final BybitSdkMarketDataGateway marketDataGateway;
    private final BybitAccountGateway accountGateway;
    private final BybitTradeGateway tradeGateway;
    private final WorkingOrderRegistry workingOrderRegistry;
    private final FileRebalanceStateStore stateStore;
    private final EventLogger eventLogger;
    private final AlertService alertService;
    private final InstrumentSpec instrumentSpec;
    private final Consumer<String> cycleEndObserver;
    private final GridOrderPlanner orderPlanner;
    private final RebalanceFillNotifier fillNotifier;
    private final RebalanceMonitorBands monitorBands;

    private RebalanceState state;
    private BigDecimal previousReserveBaseBalance;
    private GridStrategyEngine rebalanceEngine;
    private StrategyLedger rebalanceLedger;
    private LiveCommandExecutor rebalanceCommandExecutor;
    private final Set<String> processedExecutionIds = ConcurrentHashMap.newKeySet();
    private Instant activeCycleStartedAt;
    private RebalanceProfitExit profitExit;
    private Function<BigDecimal, CurrentCycleSummary> cycleSummary;
    private RebalanceWaterExit waterExit;
    private RebalanceMonitorStore monitorStore;
    private RebalanceMonitorRule activeMonitorRule;
    private boolean orderPlacementSuspended;
    private BigDecimal restoredBaseGridQty;
    private RebalanceCycleContinuation continuation;
    private Consumer<RebalanceCycleContinuation> continuationWriter;
    private boolean continuationRecoveryFailed;
    private final RebalanceRequoteStore requoteStore;
    private RebalanceRequoteStore.Plan pendingRequote;
    private String latestTradingExecutionId;


    public RebalanceService(
            RebalanceSettings settings,
            BybitSdkMarketDataGateway marketDataGateway,
            BybitAccountGateway accountGateway,
            BybitTradeGateway tradeGateway,
            WorkingOrderRegistry workingOrderRegistry,
            FileRebalanceStateStore stateStore,
            EventLogger eventLogger,
            AlertService alertService
    ) {
        this(
                settings,
                marketDataGateway,
                accountGateway,
                tradeGateway,
                workingOrderRegistry,
                stateStore,
                eventLogger,
                alertService,
                reason -> {
                },
                null
        );
    }

    public RebalanceService(
            RebalanceSettings settings,
            BybitSdkMarketDataGateway marketDataGateway,
            BybitAccountGateway accountGateway,
            BybitTradeGateway tradeGateway,
            WorkingOrderRegistry workingOrderRegistry,
            FileRebalanceStateStore stateStore,
            EventLogger eventLogger,
            AlertService alertService,
            Consumer<String> cycleEndObserver
    ) {
        this(
                settings,
                marketDataGateway,
                accountGateway,
                tradeGateway,
                workingOrderRegistry,
                stateStore,
                eventLogger,
                alertService,
                cycleEndObserver,
                null
        );
    }

    public RebalanceService(
            RebalanceSettings settings,
            BybitSdkMarketDataGateway marketDataGateway,
            BybitAccountGateway accountGateway,
            BybitTradeGateway tradeGateway,
            WorkingOrderRegistry workingOrderRegistry,
            FileRebalanceStateStore stateStore,
            EventLogger eventLogger,
            AlertService alertService,
            Consumer<String> cycleEndObserver,
            GridOrderPlanner orderPlanner
    ) {
        this.settings = settings;
        this.marketDataGateway = marketDataGateway;
        this.monitorBands = new RebalanceMonitorBands(marketDataGateway, eventLogger);
        this.accountGateway = accountGateway;
        this.tradeGateway = tradeGateway;
        this.workingOrderRegistry = workingOrderRegistry;
        this.stateStore = stateStore;
        this.requoteStore = new RebalanceRequoteStore(settings.stateFilePath());
        this.pendingRequote = requoteStore.load();
        this.eventLogger = eventLogger;
        this.alertService = alertService;
        this.fillNotifier = new RebalanceFillNotifier(
                FeishuNotifier.fromEnvironment(System.getenv(), eventLogger)::send);
        this.cycleEndObserver = cycleEndObserver == null ? reason -> {
        } : cycleEndObserver;
        this.orderPlanner = orderPlanner;
        this.instrumentSpec = settings.enabled() ? marketDataGateway.loadInstrumentSpec(settings.symbol()) : null;
        this.state = stateStore.load().orElseGet(() -> RebalanceState.initial(settings.enabled(), settings.symbol()));
        if (state.activeOrder() != null && isRebalanceClientOrder(state.activeOrder().clientOrderId())) {
            workingOrderRegistry.trackRemote(state.activeOrder());
        }
    }

    public synchronized void configureProfitExit(
            RebalanceProfitExit.Exchange exchange,
            java.util.function.Function<BigDecimal, CurrentCycleSummary> summary,
            Consumer<FillEvent> persistenceObserver) {
        cycleSummary = summary;
        java.nio.file.Path controlPath = PathResolver.absolutePath(settings.stateFilePath() + ".profit-exit.json");
        profitExit = new RebalanceProfitExit(controlPath, settings, instrumentSpec, exchange,
                tradeGateway, workingOrderRegistry, summary, fill -> {
                    if (!processedExecutionIds.contains(fill.executionId())) {
                        onExecution(fill, "profit-exit-reconcile", () -> persistenceObserver.accept(fill));
                    }
                }, eventLogger);
        if (profitExit.armed() && settings.category() != ProductCategory.LINEAR) {
            throw new IllegalStateException("Profit exit currently supports linear cycle accounting only");
        }
        if (settings.category() == ProductCategory.LINEAR) {
            waterExit = new RebalanceWaterExit(PathResolver.absolutePath(settings.stateFilePath() + ".water-exit.json"),
                    settings, instrumentSpec, exchange, tradeGateway, workingOrderRegistry, summary, fill -> {
                        if (!processedExecutionIds.contains(fill.executionId()))
                            onExecution(fill, "water-exit-reconcile", () -> persistenceObserver.accept(fill));
                    });
        }
    }

    public synchronized void configureMonitorStore(RebalanceMonitorStore store) {
        this.monitorStore = store;
        this.activeMonitorRule = store.active().orElse(null);
    }

    Map<RebalanceMonitorRule.Interval, RebalanceMonitorBands.Band> currentMonitorBands() {
        return monitorBands.current(Instant.now());
    }

    public synchronized void configureContinuation(RebalanceCycleContinuation value,
            Consumer<RebalanceCycleContinuation> writer) {
        continuation = value;
        continuationWriter = writer;
    }

    public synchronized RebalanceCycleContinuation continuation() { return continuation; }

    public synchronized void suspendOrderPlacement() {
        orderPlacementSuspended = true;
    }

    public synchronized BigDecimal activeBaseGridQty() {
        return state.activeSide() == null ? null : cycleBaseGridQty(state.activeSide());
    }

    /** No initial-position order: restore the original ledger and recover its pair. */
    public synchronized void continueEndedCycle(List<FillRecord> fills, FillRecord end,
            RebalanceCycleContinuation context, Runnable commit, Runnable reconcileFunding) {
        if (!settings.enabled() || rebalanceCycleActive() || workingOrderRegistry.hasPendingCancellation()
                || !activeRebalanceOrders().isEmpty())
            throw new IllegalStateException("当前 Cycle 或委托尚未空闲，无法续跑");
        if (fills == null || fills.isEmpty() || end == null || end.cumulativeQty() == null
                || end.cumulativeQty().signum() == 0 || !end.symbol().equals(context.symbol())
                || !end.symbol().equals("RBAL:"+settings.symbol())
                || !fills.get(0).time().equals(context.cycleStartedAt())
                || end.price().compareTo(context.referencePrice()) != 0)
            throw new IllegalStateException("原 Cycle 的持仓或结束价证据不完整");
        MarketSnapshot market = latestCycleQuote();
        BybitAccountGateway.RebalanceAccounts accounts = accountGateway.rebalanceAccounts(settings.accountType(), settings.baseCoin(),
                settings.quoteCoin(), settings.category(), settings.symbol());
        AccountAssetSnapshot account = accounts.trading();
        Instant now = Instant.now();
        if (!fresh(market.timestamp(),now) || !fresh(account.timestamp(),now)
                || account.totalEquityUsdt().signum() <= 0
                || accounts.ratio() == null || accounts.ratio().totalEquityUsdt().signum() <= 0)
            throw new IllegalStateException("行情或账户快照过期，无法续跑");
        if (!context.contains(market.lastPrice()))
            throw new IllegalStateException("当前价格不在续跑区间内，未恢复、未下单");
        BigDecimal actual = settings.category() == ProductCategory.LINEAR
                ? account.contractPositionQty() : account.baseWalletBalance();
        // A Cycle owns only its own fills. Pre-existing account inventory is a
        // separate reserve, so total exchange position need not equal Cycle qty.
        if (actual.signum() != end.cumulativeQty().signum()
                || actual.abs().compareTo(end.cumulativeQty().abs()) < 0)
            throw new IllegalStateException("交易所实际仓位的方向或数量不足以承接原 Cycle，请先核对");
        if (profitExit != null && profitExit.armed())
            throw new IllegalStateException("仍有未解除的平仓指令，不能续跑");
        // Crash-safe order: durable ledger boundary first, then memory, then orders.
        // A failure after commit leaves the old Cycle open for normal startup recovery.
        commit.run();
        continuation = context;
        try {
            restoreActiveCycle(fills,List.of());
            verifyContinuationFunding(reconcileFunding);
            onPoll();
            eventLogger.info("rebalance.cycle.continued", Map.of("endExecutionId",end.executionId(),
                    "referencePrice",context.referencePrice(),"currentPrice",market.lastPrice(),
                    "cycleStartedAt",context.cycleStartedAt().toString()));
        } catch (RuntimeException e) {
            continuationRecoveryFailed = true;
            save(stateWith("GRID_ACTIVE","续跑已登记，恢复待核对："+e.getMessage()));
            throw new IllegalStateException("续跑已登记，恢复尚未完成；请核对状态，勿重复下单",e);
        }
    }

    public synchronized void verifyContinuationFunding(Runnable reconcileFunding) {
        if (continuation == null || continuation.ready()) return;
        reconcileFunding.run();
        RebalanceCycleContinuation verified = continuation.verified();
        continuationWriter.accept(verified); continuation = verified;
        continuationRecoveryFailed = false;
    }

    private static boolean fresh(Instant at, Instant now) {
        return at != null && !at.isAfter(now.plusSeconds(5)) && !at.isBefore(now.minusSeconds(30));
    }

    public synchronized void requestManualCycleExit() {
        if (profitExit == null || !rebalanceCycleActive() || activeCycleStartedAt == null)
            throw new IllegalStateException("No active rebalance cycle to close");
        profitExit.armManual(activeCycleStartedAt);
    }

    public synchronized BigDecimal requestManualReduction() {
        if (waterExit == null || !rebalanceCycleActive() || activeCycleStartedAt == null)
            throw new IllegalStateException("没有运行中的 Cycle");
        if (profitExit != null && profitExit.armed())
            throw new IllegalStateException("当前 Cycle 已有平仓指令，请等待完成");
        BigDecimal qty = waterExit.requestManualReduction(latestCycleQuote());
        eventLogger.info("rebalance.water.manual-reduce", Map.of("qty", qty, "cycleStartedAt", activeCycleStartedAt.toString()));
        save(stateWith("GRID_ACTIVE", waterExit.message()));
        return qty;
    }

    public synchronized boolean resumeAfterManualCycleExit() {
        return profitExit != null && profitExit.releaseCompletedManual();
    }

    public synchronized BigDecimal requestManualAddition() {
        if (waterExit == null || !rebalanceCycleActive() || activeCycleStartedAt == null)
            throw new IllegalStateException("没有运行中的 Cycle");
        if (profitExit != null && profitExit.armed())
            throw new IllegalStateException("当前 Cycle 已有平仓指令，请等待完成");
        BigDecimal qty = waterExit.requestManualAddition(latestCycleQuote());
        eventLogger.info("rebalance.water.manual-add", Map.of("qty", qty, "cycleStartedAt", activeCycleStartedAt.toString()));
        save(stateWith("GRID_ACTIVE", waterExit.message()));
        return qty;
    }

    public synchronized boolean isManualAdjustmentOrder(String clientOrderId) {
        return RebalanceManualAdjustment.isManualOrder(clientOrderId)
                || (waterExit != null && waterExit.isManualAdjustmentOrder(clientOrderId));
    }

    public synchronized BigDecimal gridReferencePrice() {
        return rebalanceLedger == null ? null : rebalanceLedger.snapshot().lastFillPrice();
    }

    public synchronized void onPoll() {
        if (orderPlacementSuspended) return;
        if (!settings.enabled()) {
            save(stateWith("DISABLED", "rebalance disabled"));
            return;
        }
        if (continuationRecoveryFailed || (continuation != null && !continuation.ready())) {
            save(stateWith("GRID_ACTIVE","续跑恢复待核对，自动下单保持阻断"));
            return;
        }
        try {
            boolean refreshIndicators = canRefreshIndicators();
            List<RebalanceMonitorRule> idleMonitorRules = null;
            if (refreshIndicators && monitorStore != null && monitorStore.configured()) {
                idleMonitorRules = monitorStore.rules();
                // Combined rules load the requested periods separately from the latest price.
                refreshIndicators = idleMonitorRules.stream().noneMatch(rule -> rule.enabled() && rule.bollinger() != null);
            }
            MarketSnapshot marketSnapshot = refreshIndicators
                    ? marketDataGateway.latestSnapshot(settings.symbol())
                    : latestCycleQuote();
            BybitAccountGateway.RebalanceAccounts accounts = accountGateway.rebalanceAccounts(
                    settings.accountType(),
                    settings.baseCoin(),
                    settings.quoteCoin(),
                    settings.category(),
                    settings.symbol()
            );
            AccountAssetSnapshot accountSnapshot = accounts.ratio();
            if (continuation != null && (!fresh(marketSnapshot.timestamp(),Instant.now())
                    || !fresh(accounts.trading().timestamp(),Instant.now()))) {
                save(stateWith("GRID_ACTIVE","续跑行情或账户快照过期，暂停挂单")); return;
            }
            if (continuation != null && rebalanceCycleActive() && !continuation.contains(marketSnapshot.lastPrice())) {
                cancelActiveOrder("continuation price outside saved range");
                String message = "续跑价格超出保存区间，暂停挂单";
                save(accountSnapshot == null ? stateWith("GRID_ACTIVE", message)
                        : stateForSnapshot("GRID_ACTIVE", marketSnapshot, accountSnapshot, state.targetRatio(),
                                state.currentRatio(), state.ratioSamples(), message));
                return;
            }
            if (profitExit != null && profitExit.poll(marketSnapshot, activeCycleStartedAt)) {
                if (profitExit.complete() && rebalanceCycleActive()) {
                    if (waterExit != null) waterExit.finishExternalExit();
                    cycleEndObserver.accept(profitExit.message());
                    rebalanceEngine = null;
                    rebalanceLedger = null;
                    rebalanceCommandExecutor = null;
                    activeCycleStartedAt = null;
                    continuation = null;
                    restoredBaseGridQty = null;
                    clearActiveMonitorRule();
                }
                if (profitExit.complete() && activeMonitorRule != null) clearActiveMonitorRule();
                save(stateWith(profitExit.complete() || !rebalanceCycleActive() ? "IDLE" : "GRID_ACTIVE", profitExit.message()));
                return;
            }
            if (accountSnapshot == null) {
                previousReserveBaseBalance = null;
                boolean active = rebalanceCycleActive();
                if (active && pollWaterExit(marketSnapshot, null, state.targetRatio(), state.currentRatio(),
                        state.ratioSamples(), rebalanceGridFlat(cycleEntrySide()))) {
                    return;
                }
                save(stateWith(active ? "GRID_ACTIVE" : "WAITING",
                        "子账户资产待核对，暂停比例触发：" + accounts.reserveIssue()));
                return;
            }
            BigDecimal price = marketSnapshot.lastPrice();
            BigDecimal totalEquity = accountSnapshot.totalEquityUsdt();
            if (price.signum() <= 0 || totalEquity.signum() <= 0) {
                save(stateWith("WAITING", "missing price or account equity"));
                return;
            }
            BigDecimal rawRatio = accountSnapshot.baseValue(price).divide(totalEquity, 8, RoundingMode.HALF_UP);
            boolean abruptAssetChange = abruptAssetChange(accountSnapshot);
            boolean reserveChanged = false;
            boolean reserveConfigured = !accounts.reserveSubaccountUid().isEmpty();
            if (reserveConfigured) {
                BigDecimal reserveBaseBalance = accountSnapshot.baseWalletBalance().subtract(accounts.trading().baseWalletBalance());
                reserveChanged = previousReserveBaseBalance == null || previousReserveBaseBalance.compareTo(reserveBaseBalance) != 0;
                previousReserveBaseBalance = reserveBaseBalance;
            }
            List<BigDecimal> samples = abruptAssetChange || reserveChanged ? List.of(rawRatio) : nextSamples(rawRatio);
            int requiredSamples = Math.max(1, settings.confirmationSamples());
            if (abruptAssetChange || reserveChanged || samples.size() < requiredSamples) {
                boolean active = reserveConfigured && rebalanceCycleActive();
                BigDecimal target = active ? lockedCycleTargetRatio(state.targetRatio()) : targetRatio(price, false);
                if (active && pollWaterExit(marketSnapshot, accountSnapshot, target, rawRatio, samples,
                        rebalanceGridFlat(cycleEntrySide()))) {
                    return;
                }
                save(stateForSnapshot(active ? "GRID_ACTIVE" : "WAITING", marketSnapshot, accountSnapshot, target, rawRatio, samples,
                        abruptAssetChange
                                ? "asset snapshot changed abruptly; waiting for confirmation samples"
                                : "waiting for ratio confirmation samples"));
                return;
            }
            BigDecimal currentRatio = average(samples);
            if (rebalanceCycleActive()) {
                BigDecimal targetRatio = settings.mode() == RebalanceMode.AUTO_CYCLE
                        ? BigDecimal.ONE
                        : targetRatio(price, true);
                BigDecimal lockedTargetRatio = lockedCycleTargetRatio(targetRatio);
                TradeSide cycleSide = cycleEntrySide();
                boolean flat = rebalanceGridFlat(cycleSide);
                if (continuation != null && !continuation.targetRearmed()
                        && !targetReached(currentRatio,lockedTargetRatio,cycleSide)) {
                    RebalanceCycleContinuation next = continuation.rearmed();
                    continuationWriter.accept(next); continuation = next;
                }
                boolean reached = !flat && (continuation == null || continuation.targetRearmed())
                        && !(profitExit != null && profitExit.armed())
                        && targetReached(currentRatio, lockedTargetRatio, cycleSide);
                if (pollWaterExit(marketSnapshot, accountSnapshot, lockedTargetRatio, currentRatio, samples, reached || flat)) {
                    return;
                }
                if (reached || flat) {
                    String reason = reached
                            ? "target ratio reached; rebalance grid stopped"
                            : rebalanceGridFlatReason(cycleSide);
                    stopRebalanceGrid(reason);
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, lockedTargetRatio, currentRatio, samples,
                            reason));
                    return;
                }
                cancelOrphanOrdersIfNeeded();
                requoteTimedOutPairIfNeeded(marketSnapshot);
                recoverMissingPairIfNeeded(marketSnapshot);
                save(stateForSnapshot("GRID_ACTIVE", marketSnapshot, accountSnapshot, lockedTargetRatio, currentRatio, samples,
                        rebalanceGridRunning()
                                ? profitExit != null && profitExit.armed() ? profitExit.message() : "rebalance grid running with locked target ratio"
                                : "rebalance cycle active; waiting for grid fills or target"));
                return;
            }
            if (waterExit != null && waterExit.frozen()
                    && waterExit.poll(marketSnapshot, null, false)) {
                save(stateWith("WAITING", waterExit.message()));
                return;
            }
            if (monitorStore != null && monitorStore.configured()) {
                if (activeMonitorRule != null) clearActiveMonitorRule();
                if (!idleForMonitorStart()) {
                    save(stateForSnapshot("WAITING", marketSnapshot, accountSnapshot, BigDecimal.ZERO,
                            currentRatio, samples, "monitor waiting for Cycle and orders to become idle"));
                    return;
                }
                List<RebalanceMonitorRule> rules = idleMonitorRules == null ? monitorStore.rules() : idleMonitorRules;
                RebalanceMonitorRule selected = null;
                boolean waitingForBands = false;
                for (RebalanceMonitorRule rule : rules) {
                    if (!rule.matchesPriceAndRatio(price, currentRatio)) continue;
                    var condition = rule.bollinger();
                    if (condition != null) {
                        var band = monitorBands.load(settings.symbol(), condition.interval(), marketSnapshot.timestamp());
                        if (band == null || !fresh(marketSnapshot.timestamp(), Instant.now())) {
                            waitingForBands = true;
                            continue;
                        }
                        if (!condition.matches(price, band)) continue;
                    }
                    selected = rule;
                    break;
                }
                if (selected == null) {
                    // Load bands for the dashboard even while the fixed price or ratio prevents entry.
                    rules.stream().filter(RebalanceMonitorRule::enabled)
                            .map(RebalanceMonitorRule::bollinger).filter(java.util.Objects::nonNull)
                            .map(RebalanceMonitorRule.BollingerCondition::interval).distinct()
                            .forEach(interval -> monitorBands.load(settings.symbol(), interval, marketSnapshot.timestamp()));
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, BigDecimal.ZERO,
                            currentRatio, samples, waitingForBands ? "等待布林带数据或最新价格"
                                    : "monitor waiting for an enabled price and ratio condition"));
                    return;
                }
                if (!monitorStore.activate(rules, selected)) {
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, BigDecimal.ZERO,
                            currentRatio, samples, "监控配置已更新，等待下次判定"));
                    return;
                }
                activeMonitorRule = selected;
                startRebalanceGrid(marketSnapshot, accountSnapshot, selected.side(),
                        selected.gridQty().multiply(selected.initialSteps()),
                        selected.targetRatio(), currentRatio, samples);
                if (!rebalanceCycleActive()) clearActiveMonitorRule();
                return;
            }
            if (settings.mode() == RebalanceMode.AUTO_CYCLE) {
                BigDecimal totalEquityBtc = totalEquity.divide(price, 8, RoundingMode.HALF_UP);
                if (currentRatio.compareTo(BigDecimal.ONE) >= 0) {
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, BigDecimal.ONE, currentRatio, samples,
                            "auto cycle idle; BTC ratio reached 100%"));
                    return;
                }
                if (totalEquityBtc.compareTo(settings.autoMinTotalBtc()) <= 0) {
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, BigDecimal.ONE, currentRatio, samples,
                            "auto cycle waiting; total equity " + totalEquityBtc.stripTrailingZeros().toPlainString()
                                    + " BTC must be greater than "
                                    + settings.autoMinTotalBtc().stripTrailingZeros().toPlainString() + " BTC"));
                    return;
                }
                BigDecimal initialQty = settings.autoBaseGridQty().multiply(settings.autoInitialSteps());
                startRebalanceGrid(marketSnapshot, accountSnapshot, TradeSide.BUY, initialQty,
                        BigDecimal.ONE, currentRatio, samples);
                return;
            }
            if (settings.mode() == RebalanceMode.AUTO_SHORT_CYCLE
                    || settings.mode() == RebalanceMode.AUTO_LONG_BELOW) {
                RebalanceBand shortBand = settings.bands().stream()
                        .min(Comparator.comparing(RebalanceBand::priceFloor))
                        .orElseThrow(() -> new IllegalStateException("auto short cycle requires a price threshold and target ratio"));
                BigDecimal thresholdPrice = shortBand.priceFloor();
                BigDecimal shortTargetRatio = shortBand.targetRatio();
                if (!idleForAutoCycleStart()) {
                    save(stateForSnapshot(state.status(), marketSnapshot, accountSnapshot, shortTargetRatio, currentRatio, samples,
                            "automatic cycle start blocked; state must be IDLE with no active cycle or orders"));
                    return;
                }
                if (price.compareTo(thresholdPrice) < 0) {
                    if (currentRatio.compareTo(BigDecimal.ONE) >= 0) {
                        save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, BigDecimal.ONE, currentRatio, samples,
                                "auto long cycle idle; BTC ratio reached 100%"));
                        return;
                    }
                    BigDecimal initialQty = settings.autoBaseGridQty().multiply(settings.autoInitialSteps());
                    startRebalanceGrid(marketSnapshot, accountSnapshot, TradeSide.BUY, initialQty,
                            BigDecimal.ONE, currentRatio, samples);
                    return;
                }
                if (settings.mode() == RebalanceMode.AUTO_LONG_BELOW) {
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, BigDecimal.ONE, currentRatio, samples,
                            "auto long cycle waiting; BTC price must be below "
                                    + thresholdPrice.stripTrailingZeros().toPlainString()));
                    return;
                }
                if (price.compareTo(thresholdPrice) == 0) {
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, shortTargetRatio, currentRatio, samples,
                            "automatic cycle waiting; BTC price equals trigger threshold "
                                    + thresholdPrice.stripTrailingZeros().toPlainString()));
                    return;
                }
                if (currentRatio.compareTo(shortTargetRatio) <= 0) {
                    save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, shortTargetRatio, currentRatio, samples,
                            "auto short cycle idle; BTC ratio reached target"));
                    return;
                }
                BigDecimal targetBaseQty = totalEquity.multiply(shortTargetRatio).divide(price, 8, RoundingMode.HALF_UP);
                BigDecimal rawQty = accountSnapshot.netBaseQty().subtract(targetBaseQty);
                if (rawQty.signum() <= 0) {
                    save(stateForSnapshot("WAITING", marketSnapshot, accountSnapshot, shortTargetRatio, currentRatio, samples,
                            "calculated short quantity is below tradable minimum"));
                    return;
                }
                startRebalanceGrid(marketSnapshot, accountSnapshot, TradeSide.SELL, rawQty,
                        shortTargetRatio, currentRatio, samples);
                return;
            }
            BigDecimal targetRatio = targetRatio(price, false);
            BigDecimal ratioDiff = targetRatio.subtract(currentRatio);
            if (ratioDiff.abs().compareTo(settings.ratioThreshold()) <= 0) {
                save(stateForSnapshot("IDLE", marketSnapshot, accountSnapshot, targetRatio, currentRatio, samples,
                        "ratio within threshold"));
                return;
            }
            TradeSide side = ratioDiff.signum() > 0 ? TradeSide.BUY : TradeSide.SELL;
            BigDecimal targetBaseQty = totalEquity.multiply(targetRatio).divide(price, 8, RoundingMode.HALF_UP);
            BigDecimal rawQty = targetBaseQty.subtract(accountSnapshot.netBaseQty()).abs();
            if (settings.category() == ProductCategory.SPOT && side == TradeSide.SELL) {
                rawQty = rawQty.min(accounts.trading().baseWalletBalance().max(BigDecimal.ZERO));
            }
            if (rawQty.signum() <= 0) {
                save(stateForSnapshot("WAITING", marketSnapshot, accountSnapshot, targetRatio, currentRatio, samples,
                        "calculated quantity is below tradable minimum"));
                return;
            }
            startRebalanceGrid(marketSnapshot, accountSnapshot, side, rawQty, targetRatio, currentRatio, samples);
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.poll.failed", Map.of("symbol", settings.symbol(), "message", e.getMessage()));
            alertService.warning("REBALANCE_POLL_FAILED", "Rebalance polling failed", Map.of(
                    "symbol", settings.symbol(),
                    "message", e.getMessage()
            ));
            save(stateWith("ERROR", e.getMessage()));
        }
    }

    private boolean pollWaterExit(MarketSnapshot market, AccountAssetSnapshot account, BigDecimal target,
                                  BigDecimal ratio, List<BigDecimal> samples, boolean finishCycle) {
        if (waterExit == null) return false;
        String previousPhase = waterExit.phase();
        boolean blocked = waterExit.poll(market, activeCycleStartedAt, finishCycle);
        if (!waterExit.phase().equals(previousPhase)) {
            eventLogger.info("rebalance.water.phase", Map.of("from", previousPhase,
                    "to", waterExit.phase(), "message", waterExit.message()));
        }
        if (!blocked) return false;
        String message = waterExit.message();
        boolean complete = waterExit.complete();
        if (complete) stopRebalanceGrid(message);
        String status = complete ? "IDLE" : "GRID_ACTIVE";
        save(account == null ? stateWith(status, message) : stateForSnapshot(status, market, account, target, ratio, samples, message));
        return true;
    }

    public synchronized void restoreActiveCycle(List<FillRecord> fills, List<WorkingOrder> openOrders) {
        List<FillRecord> tradingFills = fills == null ? List.of() : fills.stream()
                .filter(fill -> fill != null && ("BUY".equals(fill.side()) || "SELL".equals(fill.side())))
                .toList();
        tradingFills.stream()
                .map(FillRecord::executionId)
                .filter(executionId -> executionId != null && !executionId.isBlank())
                .forEach(processedExecutionIds::add);
        List<WorkingOrder> activeOrders = openOrders == null ? List.of() : openOrders.stream()
                .filter(order -> order != null && order.status() == OrderStatus.NEW)
                .filter(order -> isRebalanceClientOrder(order.clientOrderId()))
                .toList();
        if (tradingFills.isEmpty() && activeOrders.isEmpty()) {
            return;
        }
        latestTradingExecutionId = tradingFills.isEmpty() ? null : tradingFills.get(tradingFills.size()-1).executionId();
        BigDecimal netQty = tradingFills.isEmpty()
                ? BigDecimal.ZERO
                : zero(tradingFills.get(tradingFills.size() - 1).cumulativeQty());
        if (netQty.signum() == 0 && activeOrders.isEmpty()) {
            return;
        }
        TradeSide entrySide = tradingFills.isEmpty()
                ? (netQty.signum() < 0 ? TradeSide.SELL : TradeSide.BUY)
                : ("SELL".equals(tradingFills.get(0).side()) ? TradeSide.SELL : TradeSide.BUY);
        if (!tradingFills.isEmpty()) {
            restoredBaseGridQty = savedCycleGridQty(tradingFills.get(0));
        }
        for (FillRecord fill : tradingFills) {
            fillNotifier.accept(new FillEvent(fill.executionId(), fill.symbol(), fill.clientOrderId(),
                    TradeSide.valueOf(fill.side()), fill.qty(), fill.price(), fill.time()),
                    cycleBaseGridQty(entrySide), true);
        }
        ensureCommandExecutor(entrySide, activeMonitorRule == null ? settings.maxInitialSteps() : activeMonitorRule.initialSteps());
        if (!tradingFills.isEmpty()) {
            rebalanceLedger.restore(snapshotFromFills(tradingFills, netQty));
            FillRecord referenceOrder = tradingFills.stream().filter(f -> !RebalanceManualAdjustment.isManual(f))
                    .reduce((a,b) -> b).orElse(null);
            ((RebalanceStrategyLedger)rebalanceLedger).restoreReferenceOrder(referenceOrder == null ? null : referenceOrder.clientOrderId());
            activeCycleStartedAt = tradingFills.get(0).time();
            if (continuation != null && waterExit != null)
                waterExit.resumeCompletedForContinuation(activeCycleStartedAt);
            if (continuation != null && continuation.cycleStartedAt().equals(activeCycleStartedAt)
                    && tradingFills.stream().noneMatch(f -> !RebalanceManualAdjustment.isManual(f)
                        && !f.time().isBefore(continuation.resumedAt()))) {
                StrategyLedgerSnapshot old = rebalanceLedger.snapshot();
                rebalanceLedger.restore(new StrategyLedgerSnapshot(old.symbol(),old.netQty(),old.avgEntryPrice(),
                        old.realizedPnl(),old.floatingPnl(),old.previousFillPrice(),continuation.referencePrice(),
                        old.lastFillSide(),old.lastFillZone(),old.consecutiveBuyFills(),old.consecutiveSellFills(),
                        old.inventoryMode(),old.updatedAt()));
            }

        }
        BigDecimal restoredTargetRatio = continuation != null
                ? continuation.targetRatio() : restoredCycleTargetRatio(tradingFills);
        ActiveOrderPair pair = activePairFromOrders(activeOrders);
        rebalanceEngine.restore(
                new StrategyRuntimeState(pair == null ? GridState.WAITING_TRIGGER : GridState.GRID_ACTIVE, pair, Instant.now()),
                pair == null ? null : restoredPairSpacing(pair)
        );
        save(new RebalanceState(
                settings.enabled(),
                settings.symbol(),
                "GRID_ACTIVE",
                restoredTargetRatio,
                state.currentRatio(),
                state.baseBalance(),
                state.contractPositionQty(),
                state.netBaseQty(),
                state.totalEquityUsdt(),
                state.lastPrice(),
                entrySide,
                null,
                Instant.now(),
                null,
                state.ratioSamples(),
                Instant.now(),
                pair == null ? "rebalance cycle restored; waiting to recover grid pair" : "rebalance cycle restored from persisted fills and open orders"
        ));
        eventLogger.info("rebalance.cycle.restored", Map.of(
                "symbol", settings.symbol(),
                "fills", tradingFills.size(),
                "openOrders", activeOrders.size(),
                "netQty", netQty,
                "targetRatio", restoredTargetRatio
        ));
    }

    private BigDecimal restoredCycleTargetRatio(List<FillRecord> tradingFills) {
        if (activeMonitorRule != null) return currentMonitorTargetRatio();
        for (FillRecord fill : tradingFills) {
            if (fill.configJson() == null || fill.configJson().isBlank()) {
                continue;
            }
            try {
                JsonNode target = OBJECT_MAPPER.readTree(fill.configJson()).path("targetRatio");
                if (!target.isMissingNode() && !target.isNull()) {
                    BigDecimal value = target.decimalValue();
                    if (value.signum() > 0) {
                        return value;
                    }
                }
            } catch (RuntimeException | java.io.IOException ignored) {
                // Older cycle metadata may not be JSON; fall back to the persisted state.
            }
        }
        return state.targetRatio();
    }

    static BigDecimal savedCycleGridQty(FillRecord fill) {
        if (fill == null || fill.configJson() == null || fill.configJson().isBlank()) return null;
        try {
            JsonNode value = OBJECT_MAPPER.readTree(fill.configJson()).path("cycleBaseGridQty");
            if (value.isNumber() && value.decimalValue().signum() > 0) return value.decimalValue();
        } catch (java.io.IOException ignored) {
            // Legacy records may not contain JSON.
        }
        return null;
    }

    public synchronized Map<String,Object> previewEndedCycle(List<FillRecord> fills, FillRecord end, BigDecimal baseGridQty) {
        if(settings.category()!=ProductCategory.LINEAR)throw new IllegalStateException("历史 Cycle 续跑预览当前仅支持 USDT 合约");
        MarketSnapshot market = latestCycleQuote();
        AccountAssetSnapshot account=accountGateway.walletSnapshot(settings.accountType(),settings.baseCoin(),settings.quoteCoin(),settings.category(),settings.symbol());
        if(!fresh(market.timestamp(),Instant.now()) || !fresh(account.timestamp(),Instant.now()))
            throw new IllegalStateException("行情或账户快照过期，请等待更新");
        if(account.contractPositionQty().signum()!=end.cumulativeQty().signum()
                || account.contractPositionQty().abs().compareTo(end.cumulativeQty().abs())<0)
            throw new IllegalStateException("实际合约仓位不足以承接所选 Cycle");
        StrategyLedgerSnapshot old=snapshotFromFills(fills,end.cumulativeQty(),true);
        StrategyLedgerSnapshot ledger=new StrategyLedgerSnapshot(old.symbol(),old.netQty(),old.avgEntryPrice(),old.realizedPnl(),old.floatingPnl(),
                old.previousFillPrice(),end.price(),old.lastFillSide(),old.lastFillZone(),old.consecutiveBuyFills(),old.consecutiveSellFills(),old.inventoryMode(),old.updatedAt());
        BigDecimal buyCarry=BigDecimal.ZERO,sellCarry=BigDecimal.ZERO;
        for(FillRecord f:fills)try{
            JsonNode metadata=OBJECT_MAPPER.readTree(f.configJson()==null?"{}":f.configJson());
            if(metadata.hasNonNull("buyGridRoundingCarryQty"))buyCarry=new BigDecimal(metadata.get("buyGridRoundingCarryQty").asText());
            if(metadata.hasNonNull("sellGridRoundingCarryQty"))sellCarry=new BigDecimal(metadata.get("sellGridRoundingCarryQty").asText());
        }catch(java.io.IOException e){throw new IllegalStateException("原 Cycle 参数记录无法解析",e);}
        var rounding=new com.btcgrid.strategy.model.QuantityRoundingState(buyCarry,sellCarry);
        GridOrderPlanner planner=new GridOrderPlanner(new ClientOrderIdFactory("PREVIEW"),BigDecimal.ONE,
                (m,l,p,q)->false,(m,l,p,q)->false,s->com.btcgrid.strategy.model.ProfitSizingState.empty(),s->rounding);
        TradeSide side = end.cumulativeQty().signum() > 0 ? TradeSide.BUY : TradeSide.SELL;
        var pair=planner.planPairedOrders(gridConfig(side, settings.maxInitialSteps(), baseGridQty),
                instrumentSpec,market,ledger,end.price(),null,false,"continuation-preview");
        List<OrderIntent> orders=new ArrayList<>();
        if(pair!=null){if(pair.buyOrder()!=null)orders.add(pair.buyOrder());if(pair.sellOrder()!=null)orders.add(pair.sellOrder());}
        if(orders.isEmpty())throw new IllegalStateException("当前参数无法生成有效委托，请核对数量限制");
        return Map.of("currentPrice",market.lastPrice(),"orders",orders);
    }

    public synchronized void ignoreHistoricalExecutions(Set<String> executionIds) { processedExecutionIds.addAll(executionIds); }

    public synchronized boolean onExecution(FillEvent fillEvent, String source) {
        return onExecution(fillEvent, source, () -> {
        });
    }

    public synchronized boolean onExecution(
            FillEvent fillEvent,
            String source,
            Runnable afterLedgerApplied
    ) {
        if (!isRebalanceFill(fillEvent)) {
            return false;
        }
        if (fillEvent.executionId() != null
                && !fillEvent.executionId().isBlank()
                && !processedExecutionIds.add(fillEvent.executionId())) {
            // A later standard execution message may carry the fee omitted by
            // an earlier fast message. Keep strategy processing idempotent but
            // let the persistence observer reconcile richer accounting data.
            if (afterLedgerApplied != null) {
                afterLedgerApplied.run();
            }
            eventLogger.warn("rebalance.fill.duplicate", Map.of(
                    "source", source,
                    "executionId", fillEvent.executionId(),
                    "clientOrderId", fillEvent.clientOrderId(),
                    "symbol", fillEvent.symbol()
            ));
            return false;
        }
        if (orderPlacementSuspended) {
            if (afterLedgerApplied != null) afterLedgerApplied.run();
            return true;
        }
        latestTradingExecutionId = fillEvent.executionId();
        discardPendingRequote();
        workingOrderRegistry.markFilled(fillEvent.clientOrderId(), fillEvent.fillTime() == null ? Instant.now() : fillEvent.fillTime());
        if (activeCycleStartedAt == null) {
            activeCycleStartedAt = fillEvent.fillTime() == null ? Instant.now() : fillEvent.fillTime();
        }
        eventLogger.info("rebalance.fill.received", Map.of(
                "source", source,
                "executionId", fillEvent.executionId(),
                "clientOrderId", fillEvent.clientOrderId(),
                "symbol", fillEvent.symbol(),
                "side", fillEvent.side().name(),
                "qty", fillEvent.fillQty(),
                "price", fillEvent.fillPrice()
        ));
        boolean cycleWasActive = rebalanceCycleActive();
        TradeSide cycleSide = cycleEntrySide();
        boolean fillObserved = false;
        BigDecimal notificationBaseQty = cycleBaseGridQty(cycleSide == null ? fillEvent.side() : cycleSide);
        MarketSnapshot fillMarketSnapshot = null;
        boolean manualAdjustment = isManualAdjustmentOrder(fillEvent.clientOrderId());
        boolean correction = isAccountingOnlyCorrectionOrder(fillEvent.clientOrderId());
        boolean engineReady = rebalanceEngine != null && rebalanceLedger != null && rebalanceCommandExecutor != null;
        boolean profitFrozen = profitExit != null && profitExit.frozen();
        boolean waterAccountingOnly = manualAdjustment || (waterExit != null && waterExit.frozen())
                || (continuation != null && (!continuation.ready() || continuationRecoveryFailed));
        if (!waterAccountingOnly && !profitFrozen && (continuation != null || waterExit != null || (engineReady && !correction))) {
            try {
                fillMarketSnapshot = latestCycleQuote();
                waterAccountingOnly = continuation != null && (!fresh(fillMarketSnapshot.timestamp(), Instant.now())
                        || !continuation.contains(fillMarketSnapshot.lastPrice()));
                if (waterExit != null && !waterAccountingOnly) {
                    waterExit.beforeFill(fillEvent, fillMarketSnapshot);
                    waterAccountingOnly = waterExit.frozen();
                    if (waterAccountingOnly) eventLogger.info("rebalance.water.fill-freeze", Map.of("executionId", fillEvent.executionId()));
                }
            } catch (RuntimeException e) {
                // Execution accounting must succeed even when a market/evidence request fails.
                waterAccountingOnly = true;
                eventLogger.warn("rebalance.fill.market-check.failed", Map.of("message", String.valueOf(e.getMessage())));
            }
        }
        if ((correction || profitFrozen || waterAccountingOnly) && rebalanceLedger != null) {
            StrategyLedgerSnapshot reference = manualAdjustment ? rebalanceLedger.snapshot() : null;
            rebalanceLedger.applyFill(fillEvent);
            if (reference != null && rebalanceLedger.snapshot().netQty().signum() != 0) {
                StrategyLedgerSnapshot accounting = rebalanceLedger.snapshot();
                rebalanceLedger.restore(new StrategyLedgerSnapshot(
                        accounting.symbol(), accounting.netQty(), accounting.avgEntryPrice(), accounting.realizedPnl(),
                        accounting.floatingPnl(), reference.previousFillPrice(), reference.lastFillPrice(),
                        reference.lastFillSide(), reference.lastFillZone(), reference.consecutiveBuyFills(),
                        reference.consecutiveSellFills(), accounting.inventoryMode(), accounting.updatedAt()));
            }
            recordAndNotifyFill(fillEvent, notificationBaseQty, afterLedgerApplied, fillMarketSnapshot);
            fillObserved = true;
            eventLogger.info("rebalance.fill.correction-applied", Map.of(
                    "executionId", fillEvent.executionId(),
                    "clientOrderId", fillEvent.clientOrderId(),
                    "symbol", fillEvent.symbol(),
                    "side", fillEvent.side().name(),
                    "qty", fillEvent.fillQty()
            ));
        } else if (engineReady) {
            MarketSnapshot marketSnapshot = fillMarketSnapshot;
            List<StrategyCommand> commands = rebalanceEngine.onFill(fillEvent, marketSnapshot,
                    () -> recordAndNotifyFill(fillEvent, notificationBaseQty, afterLedgerApplied, marketSnapshot));
            fillObserved = true;
            List<String> failures = rebalanceCommandExecutor.execute(commands, rebalanceLedger.snapshot());
            if (!failures.isEmpty()) {
                eventLogger.error("rebalance.grid.command.failed", Map.of(
                        "symbol", settings.symbol(),
                        "message", failures.get(0)
                ));
            }
            if (rebalanceGridFlat(cycleSide)) {
                String reason = rebalanceGridFlatReason(cycleSide);
                stopRebalanceGrid(reason);
                save(stateWith("IDLE", reason));
                return true;
            }
        }
        if (!fillObserved) {
            recordAndNotifyFill(fillEvent, notificationBaseQty, afterLedgerApplied, fillMarketSnapshot);
        }
        boolean cycleStillActive = cycleWasActive || rebalanceCycleActive();
        save(new RebalanceState(
                settings.enabled(),
                settings.symbol(),
                cycleStillActive ? "GRID_ACTIVE" : "FILLED",
                state.targetRatio(),
                state.currentRatio(),
                state.baseBalance(),
                state.contractPositionQty(),
                state.netBaseQty(),
                state.totalEquityUsdt(),
                fillEvent.fillPrice(),
                cycleStillActive ? cycleSide : null,
                null,
                null,
                null,
                state.ratioSamples(),
                Instant.now(),
                cycleStillActive ? "rebalance grid fill processed" : "rebalance order filled"
        ));
        return true;
    }

    private void recordAndNotifyFill(FillEvent fill, BigDecimal baseQty,
            Runnable persistenceObserver, MarketSnapshot marketSnapshot) {
        if (persistenceObserver != null) {
            persistenceObserver.run();
        }
        fillNotifier.accept(fill, baseQty, false, () -> notificationCycleSummary(marketSnapshot), settings.quoteCoin());
    }

    private CurrentCycleSummary notificationCycleSummary(MarketSnapshot marketSnapshot) {
        if (cycleSummary == null) {
            return null;
        }
        try {
            var quote = marketSnapshot == null ? marketDataGateway.latestQuote(settings.symbol()) : null;
            BigDecimal markPrice = marketSnapshot == null
                    ? (quote == null ? null : quote.markPrice())
                    : marketSnapshot.markPrice();
            if (markPrice == null || markPrice.signum() <= 0) {
                return null;
            }
            return cycleSummary.apply(markPrice);
        } catch (RuntimeException e) {
            eventLogger.warn("rebalance.feishu.cycle-pnl.unavailable", Map.of("reason", e.getClass().getSimpleName()));
            return null;
        }
    }

    private MarketSnapshot latestCycleQuote() {
        var quote = marketDataGateway.latestQuote(settings.symbol());
        return new MarketSnapshot(settings.symbol(), quote.timestamp(), quote.lastPrice(), quote.markPrice(), null);
    }

    private boolean canRefreshIndicators() {
        return activeCycleStartedAt == null && idleForMonitorStart()
                && (waterExit == null || !waterExit.frozen())
                && (profitExit == null || !profitExit.armed() || profitExit.complete());
    }

    public synchronized boolean onOrderUpdate(String symbol, String clientOrderId, OrderStatus status, Instant updatedAt) {
        if (orderPlacementSuspended) return false;
        if (!isRebalanceClientOrder(clientOrderId) || !settings.symbol().equalsIgnoreCase(symbol)) {
            return false;
        }
        if (state != null && "IDLE".equals(state.status())
                && (status == OrderStatus.CANCELED || status == OrderStatus.EXPIRED || status == OrderStatus.FILLED)) {
            // Cycle shutdown saves IDLE after canceling the remaining opposite order. Its asynchronous
            // terminal update can arrive later and must not turn the strategy-level state back into an
            // order-level status, otherwise strict auto-cycle idle gating can never start the next cycle.
            return true;
        }
        if ((status == OrderStatus.CANCELED || status == OrderStatus.EXPIRED || status == OrderStatus.FILLED)
                && !rebalanceCycleActive()) {
            save(new RebalanceState(
                    settings.enabled(),
                    settings.symbol(),
                    status.name(),
                    state.targetRatio(),
                    state.currentRatio(),
                    state.baseBalance(),
                    state.contractPositionQty(),
                    state.netBaseQty(),
                    state.totalEquityUsdt(),
                    state.lastPrice(),
                    null,
                    null,
                    null,
                    null,
                    state.ratioSamples(),
                    updatedAt == null ? Instant.now() : updatedAt,
                    "rebalance order " + status.name().toLowerCase()
            ));
        }
        return true;
    }

    public static boolean isRebalanceClientOrder(String clientOrderId) {
        return clientOrderId != null && clientOrderId.startsWith(CLIENT_ORDER_PREFIX);
    }

    static boolean isAccountingOnlyCorrectionOrder(String clientOrderId) {
        return clientOrderId != null && (clientOrderId.contains("_PS_fix") || clientOrderId.startsWith("RBAL_WATER_")
                || RebalanceManualAdjustment.isManualOrder(clientOrderId));
    }

    public String symbol() {
        return settings.symbol();
    }

    private boolean isRebalanceFill(FillEvent fillEvent) {
        return fillEvent != null
                && settings.symbol().equalsIgnoreCase(fillEvent.symbol())
                && isRebalanceClientOrder(fillEvent.clientOrderId());
    }

    private void cancelActiveOrder(String reason) {
        List<StrategyCommand> cancels = activeRebalanceOrders().stream()
                .map(order -> StrategyCommand.cancel(order.symbol(), order.clientOrderId(), reason))
                .toList();
        if (cancels.isEmpty()) {
            return;
        }
        try {
            ensureCommandExecutor(state.activeSide() == TradeSide.BUY ? TradeSide.BUY : TradeSide.SELL, settings.maxInitialSteps());
            rebalanceCommandExecutor.execute(cancels, rebalanceLedger == null
                    ? new InMemoryStrategyLedger(settings.symbol()).snapshot()
                    : rebalanceLedger.snapshot());
            eventLogger.info("rebalance.cancel", Map.of(
                    "symbol", settings.symbol(),
                    "count", cancels.size(),
                    "reason", reason
            ));
            save(new RebalanceState(
                    settings.enabled(),
                    settings.symbol(),
                    "CANCELED",
                    state.targetRatio(),
                    state.currentRatio(),
                    state.baseBalance(),
                    state.contractPositionQty(),
                    state.netBaseQty(),
                    state.totalEquityUsdt(),
                    state.lastPrice(),
                    null,
                    null,
                    null,
                    null,
                    state.ratioSamples(),
                    Instant.now(),
                    reason
            ));
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.cancel.failed", Map.of(
                    "symbol", settings.symbol(),
                    "message", e.getMessage()
            ));
            save(stateWith("ERROR", e.getMessage()));
        }
    }

    private void startRebalanceGrid(
            MarketSnapshot marketSnapshot,
            AccountAssetSnapshot accountSnapshot,
            TradeSide side,
            BigDecimal rawQty,
            BigDecimal targetRatio,
            BigDecimal currentRatio,
            List<BigDecimal> samples
    ) {
        restoredBaseGridQty = null;
        BigDecimal effectiveSteps = effectiveInitialSteps(rawQty, side);
        if (effectiveSteps.signum() <= 0) {
            save(stateForSnapshot("WAITING", marketSnapshot, accountSnapshot, targetRatio, currentRatio, samples,
                    "calculated quantity is below initial grid size"));
            return;
        }
        ensureCommandExecutor(side, effectiveSteps);
        Instant now = Instant.now();
        activeCycleStartedAt = now;
        try {
            List<StrategyCommand> commands = rebalanceEngine.onMarket(marketSnapshot);
            List<String> failures = rebalanceCommandExecutor.execute(commands, rebalanceLedger.snapshot());
            if (!failures.isEmpty()) {
                throw new IllegalStateException(failures.get(0));
            }
            WorkingOrder activeOrder = activeRebalanceOrders().stream().findFirst().orElse(null);
            save(new RebalanceState(
                    settings.enabled(),
                    settings.symbol(),
                    "GRID_OPENING",
                    targetRatio,
                    currentRatio,
                    accountSnapshot.baseWalletBalance(),
                    accountSnapshot.contractPositionQty(),
                    accountSnapshot.netBaseQty(),
                    accountSnapshot.totalEquityUsdt(),
                    marketSnapshot.lastPrice(),
                    side,
                    activeOrder == null ? null : activeOrder.clientOrderId(),
                    now,
                    activeOrder,
                    samples,
                    now,
                    "rebalance grid initial order submitted"
            ));
            eventLogger.info("rebalance.grid.start", Map.of(
                    "symbol", settings.symbol(),
                    "mode", settings.mode().configValue(),
                    "side", side.name(),
                    "effectiveInitialSteps", effectiveSteps,
                    "baseGridQty", cycleBaseGridQty(side),
                    "targetRatio", targetRatio,
                    "currentRatio", currentRatio
            ));
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.place.failed", Map.of(
                    "symbol", settings.symbol(),
                    "message", e.getMessage()
            ));
            alertService.warning("REBALANCE_ORDER_PLACE_FAILED", "Rebalance order placement failed", Map.of(
                    "symbol", settings.symbol(),
                    "message", e.getMessage()
            ));
            save(stateWith("ERROR", e.getMessage()));
        }
    }

    private void ensureCommandExecutor(TradeSide side, BigDecimal effectiveInitialSteps) {
        GridStrategyConfig config = gridConfig(side, effectiveInitialSteps);
        if (rebalanceLedger == null || rebalanceEngine == null || rebalanceCommandExecutor == null
                || rebalanceEngine.config().entryDirection() != config.entryDirection()) {
            rebalanceLedger = new RebalanceStrategyLedger(settings.symbol());
            rebalanceEngine = new GridStrategyEngine(
                    config,
                    instrumentSpec,
                    rebalanceLedger,
                    new GridTriggerEvaluator(),
                    orderPlanner == null
                            ? new GridOrderPlanner(new ClientOrderIdFactory("RBAL"))
                            : orderPlanner,
                    true
            );
            rebalanceCommandExecutor = new LiveCommandExecutor(
                    tradeGateway,
                    workingOrderRegistry,
                    new RiskGuardService(config),
                    eventLogger,
                    alertService
            );
        }
    }

    private GridStrategyConfig gridConfig(TradeSide side, BigDecimal effectiveInitialSteps) {
        return gridConfig(side, effectiveInitialSteps, cycleBaseGridQty(side));
    }

    private GridStrategyConfig gridConfig(TradeSide side, BigDecimal effectiveInitialSteps, BigDecimal baseGridQty) {
        EntryDirection entryDirection = side == TradeSide.BUY ? EntryDirection.LONG_ONLY : EntryDirection.SHORT_ONLY;
        BigDecimal maxOrderQty = isAutoCycleMode()
                ? settings.maxOrderQty().max(baseGridQty.multiply(effectiveInitialSteps))
                : settings.maxOrderQty();
        return new GridStrategyConfig(
                settings.category(),
                settings.symbol(),
                entryDirection,
                settings.baseGridSpacing(),
                settings.gridRequoteShrinkFactor(),
                baseGridQty,
                effectiveInitialSteps,
                maxOrderQty,
                settings.maxInventoryQty(),
                settings.maxInventoryQty(),
                100,
                20,
                20,
                new BigDecimal("2.0"),
                new BigDecimal("0.01"),
                new BigDecimal("10"),
                new BigDecimal("0.30"),
                true,
                settings.orderTtl(),
                Duration.ZERO
        );
    }

    private BigDecimal effectiveInitialSteps(BigDecimal rawQty, TradeSide side) {
        BigDecimal baseQty = cycleBaseGridQty(side);
        if (rawQty == null || rawQty.signum() <= 0 || baseQty.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal stepsByTarget = rawQty.divide(baseQty, 8, RoundingMode.DOWN);
        BigDecimal maxSteps = activeMonitorRule != null ? activeMonitorRule.initialSteps() : isAutoCycleMode()
                ? settings.autoInitialSteps()
                : settings.maxInitialSteps();
        return stepsByTarget.min(maxSteps).max(BigDecimal.ZERO);
    }

    private BigDecimal cycleBaseGridQty(TradeSide side) {
        if (continuation != null && continuation.baseGridQty() != null) return continuation.baseGridQty();
        if (activeMonitorRule != null) return activeMonitorRule.gridQty();
        if (restoredBaseGridQty != null) return restoredBaseGridQty;
        if (settings.mode() == RebalanceMode.AUTO_CYCLE
                || settings.mode() == RebalanceMode.AUTO_LONG_BELOW) {
            return settings.autoBaseGridQty();
        }
        if (settings.mode() == RebalanceMode.AUTO_SHORT_CYCLE) {
            // Below the configured threshold this mode starts a long cycle using the dedicated auto quantity.
            return side == TradeSide.BUY ? settings.autoBaseGridQty() : settings.baseGridQty();
        }
        return settings.baseGridQty();
    }

    private boolean isAutoCycleMode() {
        return activeMonitorRule != null || settings.mode() == RebalanceMode.AUTO_CYCLE
                || settings.mode() == RebalanceMode.AUTO_SHORT_CYCLE
                || settings.mode() == RebalanceMode.AUTO_LONG_BELOW;
    }

    private boolean idleForAutoCycleStart() {
        return state != null
                && ("IDLE".equals(state.status()) || "ERROR".equals(state.status()))
                && rebalanceEngine == null
                && rebalanceLedger == null
                && activeRebalanceOrders().isEmpty();
    }

    private boolean idleForMonitorStart() {
        return state != null
                && ("IDLE".equals(state.status()) || "WAITING".equals(state.status())
                        || "ERROR".equals(state.status()) || "DISABLED".equals(state.status()))
                && rebalanceEngine == null && rebalanceLedger == null && activeRebalanceOrders().isEmpty();
    }

    private boolean rebalanceGridRunning() {
        return (rebalanceEngine != null && rebalanceEngine.runtimeState().state() != GridState.INIT)
                || (rebalanceLedger != null && rebalanceLedger.snapshot().netQty().signum() != 0)
                || !activeRebalanceOrders().isEmpty();
    }

    private boolean rebalanceCycleActive() {
        return rebalanceGridRunning()
                || (state != null && "GRID_ACTIVE".equals(state.status()));
    }

    private boolean rebalanceGridFlat(TradeSide cycleSide) {
        if (rebalanceLedger == null) {
            return false;
        }
        int netSign = rebalanceLedger.snapshot().netQty().signum();
        if (netSign == 0) {
            return true;
        }
        if (cycleSide == TradeSide.SELL) {
            return netSign > 0;
        }
        if (cycleSide == TradeSide.BUY) {
            return netSign < 0;
        }
        return false;
    }

    private String rebalanceGridFlatReason(TradeSide cycleSide) {
        if (rebalanceLedger == null || rebalanceLedger.snapshot().netQty().signum() == 0) {
            return "rebalance grid position is flat; stopped";
        }
        return "rebalance grid position crossed zero; stopped";
    }

    private boolean targetReached(BigDecimal currentRatio, BigDecimal targetRatio, TradeSide cycleSide) {
        if (currentRatio == null || targetRatio == null) {
            return false;
        }
        TradeSide side = cycleSide;
        if (side == null && rebalanceLedger != null) {
            side = rebalanceLedger.snapshot().netQty().signum() < 0 ? TradeSide.SELL : TradeSide.BUY;
        }
        if (side == TradeSide.SELL) {
            return currentRatio.compareTo(targetRatio) <= 0;
        }
        if (side == TradeSide.BUY) {
            return currentRatio.compareTo(targetRatio) >= 0;
        }
        return false;
    }

    private TradeSide cycleEntrySide() {
        if (state != null && state.activeSide() != null) {
            return state.activeSide();
        }
        if (rebalanceLedger != null) {
            int netSign = rebalanceLedger.snapshot().netQty().signum();
            if (netSign < 0) {
                return TradeSide.SELL;
            }
            if (netSign > 0) {
                return TradeSide.BUY;
            }
        }
        return null;
    }

    private BigDecimal lockedCycleTargetRatio(BigDecimal fallbackTargetRatio) {
        if (continuation != null) return continuation.targetRatio();
        if (activeMonitorRule != null) return currentMonitorTargetRatio();
        if (state == null || state.targetRatio() == null || state.targetRatio().signum() <= 0) {
            return fallbackTargetRatio;
        }
        return state.targetRatio();
    }

    private void stopRebalanceGrid(String reason) {
        cancelActiveOrder(reason);
        cycleEndObserver.accept(reason);
        rebalanceEngine = null;
        rebalanceLedger = null;
        rebalanceCommandExecutor = null;
        activeCycleStartedAt = null;
        continuation = null;
        restoredBaseGridQty = null;
        discardPendingRequote();
        clearActiveMonitorRule();
    }

    private void clearActiveMonitorRule() {
        if (activeMonitorRule != null && monitorStore != null) monitorStore.clearActive();
        activeMonitorRule = null;
    }

    private BigDecimal currentMonitorTargetRatio() {
        return monitorStore.activeCurrentRule()
                .map(RebalanceMonitorRule::targetRatio)
                .orElse(activeMonitorRule.targetRatio());
    }

    public Instant activeCycleStartedAt() {
        return activeCycleStartedAt;
    }

    private void recoverMissingPairIfNeeded(MarketSnapshot marketSnapshot) {
        if (rebalanceEngine == null || rebalanceLedger == null || rebalanceCommandExecutor == null) {
            return;
        }
        if (workingOrderRegistry.hasPendingCancellation()) return;
        List<WorkingOrder> activeOrders = activeRebalanceOrders();
        if (completePair(activeOrders) || rebalanceLedger.snapshot().netQty().signum() == 0) {
            return;
        }
        if (!activeOrders.isEmpty()) {
            List<StrategyCommand> cancels = activeOrders.stream()
                    .map(order -> StrategyCommand.cancel(order.symbol(), order.clientOrderId(), "rebalance-incomplete-pair"))
                    .toList();
            List<String> cancelFailures = rebalanceCommandExecutor.execute(cancels, rebalanceLedger.snapshot());
            if (!cancelFailures.isEmpty()) {
                eventLogger.error("rebalance.grid.incomplete-pair.cancel.failed", Map.of(
                        "symbol", settings.symbol(),
                        "message", cancelFailures.get(0)
                ));
                return;
            }
            // Request acceptance is not a terminal cancellation. Rebuild on a later poll after confirmation.
            if (workingOrderRegistry.hasPendingCancellation()) return;
            eventLogger.warn("rebalance.grid.incomplete-pair", Map.of(
                    "symbol", settings.symbol(),
                    "openOrders", activeOrders.size(),
                    "clientOrderIds", activeOrders.stream().map(WorkingOrder::clientOrderId).toList()
            ));
        }
        if (rebalanceEngine.runtimeState().activeOrderPair() != null
                || rebalanceEngine.runtimeState().state() == GridState.GRID_ACTIVE) {
            rebalanceEngine.restoreRuntimeState(new StrategyRuntimeState(
                    GridState.WAITING_TRIGGER,
                    null,
                    rebalanceEngine.runtimeState().lastTriggerTime()
            ));
        }
        boolean requote = validPendingRequote();
        List<StrategyCommand> commands = rebalanceEngine.recoverPairFromLastFill(marketSnapshot,
                requote ? "rebalance-timeout-requote" : "rebalance-recover-pair",
                requote ? pendingRequote.spacing() : null);
        if (commands.isEmpty()) {
            return;
        }
        List<String> failures = rebalanceCommandExecutor.execute(commands, rebalanceLedger.snapshot());
        if (!failures.isEmpty()) {
            eventLogger.error("rebalance.grid.recover-pair.failed", Map.of("symbol", settings.symbol(), "message", failures.get(0)));
        } else {
            if (requote) {
                eventLogger.info("rebalance.grid.requote.applied", Map.of("spacing",pendingRequote.spacing(),"count",commands.size()));
                discardPendingRequote();
            }
            eventLogger.info("rebalance.grid.recover-pair", Map.of("symbol", settings.symbol(), "count", commands.size()));
        }
    }

    void cancelOrphanOrdersIfNeeded() {
        if (rebalanceEngine == null || rebalanceCommandExecutor == null || rebalanceLedger == null) {
            return;
        }
        ActiveOrderPair activePair = rebalanceEngine.runtimeState().activeOrderPair();
        if (activePair == null) {
            return;
        }
        List<WorkingOrder> orphanOrders = activeRebalanceOrders().stream()
                .filter(order -> !activePair.contains(order.clientOrderId()))
                .filter(order -> !order.cancellationRequested())
                .toList();
        if (orphanOrders.isEmpty()) {
            return;
        }
        List<StrategyCommand> cancels = orphanOrders.stream()
                .map(order -> StrategyCommand.cancel(order.symbol(), order.clientOrderId(), "rebalance-orphan-order"))
                .toList();
        List<String> failures = rebalanceCommandExecutor.execute(cancels, rebalanceLedger.snapshot());
        if (!failures.isEmpty()) {
            eventLogger.error("rebalance.grid.orphan.cancel.failed", Map.of(
                    "symbol", settings.symbol(),
                    "clientOrderIds", orphanOrders.stream().map(WorkingOrder::clientOrderId).toList(),
                    "message", failures.get(0)
            ));
            return;
        }
        eventLogger.warn("rebalance.grid.orphan.canceled", Map.of(
                "symbol", settings.symbol(),
                "count", orphanOrders.size(),
                "clientOrderIds", orphanOrders.stream().map(WorkingOrder::clientOrderId).toList()
        ));
    }

    private boolean completePair(List<WorkingOrder> activeOrders) {
        if (activeOrders == null || activeOrders.isEmpty()) {
            return false;
        }
        boolean hasBuy = activeOrders.stream().anyMatch(order -> order.side() == TradeSide.BUY);
        boolean hasSell = activeOrders.stream().anyMatch(order -> order.side() == TradeSide.SELL);
        return hasBuy && hasSell;
    }

    private void requoteTimedOutPairIfNeeded(MarketSnapshot marketSnapshot) {
        if (rebalanceEngine == null || rebalanceLedger == null || rebalanceCommandExecutor == null) {
            return;
        }
        if (workingOrderRegistry.hasPendingCancellation()) return;
        GridState runtimeState = rebalanceEngine.runtimeState().state();
        if (runtimeState != GridState.GRID_ACTIVE && runtimeState != GridState.REQUOTE) {
            return;
        }
        // Once a timeout has been staged, do not shrink repeatedly while cancellation is pending.
        if (validPendingRequote()) {
            boolean oldOrdersRemain = activeRebalanceOrders().stream()
                    .anyMatch(o -> pendingRequote.canceledOrderIds().contains(o.clientOrderId()));
            if (!oldOrdersRemain) return;
            List<StrategyCommand> retryCancels = activeRebalanceOrders().stream()
                    .map(o -> StrategyCommand.cancel(o.symbol(),o.clientOrderId(),"pair-timeout")).toList();
            rebalanceCommandExecutor.execute(retryCancels,rebalanceLedger.snapshot());
            return;
        }
        List<StrategyCommand> commands = rebalanceEngine.onMarket(marketSnapshot);
        if (commands.isEmpty()) {
            return;
        }
        List<String> oldIds = commands.stream().filter(c -> c.type() == com.btcgrid.common.model.StrategyCommandType.CANCEL)
                .map(StrategyCommand::clientOrderId).toList();
        if (!oldIds.isEmpty() && commands.stream().anyMatch(c -> "pair-timeout".equals(c.reason()))) {
            RebalanceRequoteStore.Plan plan = new RebalanceRequoteStore.Plan(activeCycleStartedAt.toEpochMilli(),
                    latestTradingExecutionId,rebalanceEngine.config().toString(),rebalanceEngine.activeSpacing(),oldIds);
            requoteStore.save(plan); // Persist before the first cancellation request.
            pendingRequote = plan;
            commands = commands.stream().filter(c -> c.type() == com.btcgrid.common.model.StrategyCommandType.CANCEL).toList();
            eventLogger.info("rebalance.grid.requote.pending", Map.of("spacing",plan.spacing(),"orderIds",oldIds));
        }
        List<String> failures = rebalanceCommandExecutor.execute(commands, rebalanceLedger.snapshot());
        if (!failures.isEmpty()) {
            eventLogger.error("rebalance.grid.requote.failed", Map.of("symbol", settings.symbol(), "message", failures.get(0)));
        } else {
            eventLogger.info("rebalance.grid.requote", Map.of(
                    "symbol", settings.symbol(),
                    "count", commands.size(),
                    "shrinkFactor", settings.gridRequoteShrinkFactor()
            ));
        }
    }

    private BigDecimal restoredPairSpacing(ActiveOrderPair pair) {
        BigDecimal reference = rebalanceLedger.snapshot().lastFillPrice();
        if ((pair.buyOrder() != null && pair.buyOrder().price() == null)
                || (pair.sellOrder() != null && pair.sellOrder().price() == null)) return null;
        if (pair.buyOrder() != null && pair.sellOrder() != null)
            return pair.sellOrder().price().subtract(pair.buyOrder().price()).abs().divide(new BigDecimal("2"));
        OrderIntent order = pair.buyOrder() != null ? pair.buyOrder() : pair.sellOrder();
        return order.price().subtract(reference).abs();
    }

    private boolean validPendingRequote() {
        if (pendingRequote == null) return false;
        if (activeCycleStartedAt == null || pendingRequote.cycleStartMillis() != activeCycleStartedAt.toEpochMilli()
                || !java.util.Objects.equals(pendingRequote.latestExecutionId(),latestTradingExecutionId)
                || !pendingRequote.config().equals(rebalanceEngine.config().toString())) {
            discardPendingRequote(); return false;
        }
        // A completed replacement found after restart must not be canceled as the old pair.
        List<WorkingOrder> open = activeRebalanceOrders();
        if (!open.isEmpty() && open.stream().noneMatch(o -> pendingRequote.canceledOrderIds().contains(o.clientOrderId()))) {
            discardPendingRequote(); return false;
        }
        return true;
    }

    private void discardPendingRequote() {
        if (pendingRequote == null) return;
        pendingRequote = null;
        try { requoteStore.clear(); }
        catch (RuntimeException e) {
            // Never prevent accounting of a real fill because cleanup failed. The execution binding invalidates stale files.
            eventLogger.warn("rebalance.grid.requote.cleanup.failed",Map.of("message",String.valueOf(e.getMessage())));
        }
    }

    private StrategyLedgerSnapshot snapshotFromFills(List<FillRecord> fills, BigDecimal netQty) {
        return snapshotFromFills(fills,netQty,continuation != null);
    }

    private StrategyLedgerSnapshot snapshotFromFills(List<FillRecord> fills, BigDecimal netQty,boolean preserveSequence) {
        FillRecord last = fills.get(fills.size() - 1);
        List<FillRecord> referenceFills = new ArrayList<>();
        for (FillRecord fill : fills) {
            if (RebalanceManualAdjustment.isManual(fill)) continue;
            int tail = referenceFills.size()-1;
            if (tail >= 0 && fill.clientOrderId() != null
                    && fill.clientOrderId().equals(referenceFills.get(tail).clientOrderId())) referenceFills.set(tail,fill);
            else referenceFills.add(fill);
        }
        FillRecord reference = referenceFills.isEmpty() ? null : referenceFills.get(referenceFills.size() - 1);
        FillRecord previous = referenceFills.size() < 2 ? null : referenceFills.get(referenceFills.size() - 2);
        BigDecimal avgEntryPrice = netQty.signum() == 0
                ? BigDecimal.ZERO
                : zero(last.cumulativeValue()).divide(netQty, java.math.MathContext.DECIMAL64).abs();
        int continuedBuys=0,continuedSells=0;
        if (preserveSequence && reference != null) {
            int consecutive=0;
            for (int i=referenceFills.size()-1;i>=0;i--) {
                if (!reference.side().equals(referenceFills.get(i).side())) break;
                consecutive++;
            }
            if ("BUY".equals(reference.side())) continuedBuys=consecutive;
            else continuedSells=consecutive;
        }
        return new StrategyLedgerSnapshot(
                settings.symbol(),
                netQty,
                avgEntryPrice,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                previous == null ? BigDecimal.ZERO : zero(previous.price()),
                reference == null ? BigDecimal.ZERO : zero(reference.price()),
                reference == null ? null : "SELL".equals(reference.side()) ? TradeSide.SELL : TradeSide.BUY,
                BandZone.INSIDE_BAND,
                continuedBuys,
                continuedSells,
                InventoryMode.NORMAL,
                last.time() == null ? Instant.now() : last.time()
        );
    }

    private ActiveOrderPair activePairFromOrders(List<WorkingOrder> activeOrders) {
        OrderIntent buy = null;
        OrderIntent sell = null;
        for (WorkingOrder order : activeOrders) {
            OrderIntent intent = new OrderIntent(
                    order.symbol(),
                    order.clientOrderId(),
                    order.side(),
                    order.orderType(),
                    order.qty(),
                    order.price(),
                    order.reduceOnly(),
                    "restored-rebalance-order"
            );
            if (order.side() == TradeSide.BUY && buy == null) {
                buy = intent;
            } else if (order.side() == TradeSide.SELL && sell == null) {
                sell = intent;
            }
        }
        if (buy == null && sell == null) {
            return null;
        }
        Instant createdAt = activeOrders.stream().map(WorkingOrder::createdAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElseGet(Instant::now);
        return new ActiveOrderPair("RBAL_RESTORED_" + Instant.now().toEpochMilli(), buy, sell, createdAt);
    }

    private BigDecimal zero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private List<WorkingOrder> activeRebalanceOrders() {
        return workingOrderRegistry.snapshot().stream()
                .filter(order -> order != null && order.status() == OrderStatus.NEW)
                .filter(order -> isRebalanceClientOrder(order.clientOrderId()))
                .toList();
    }

    private BigDecimal targetRatio(BigDecimal price, boolean usePreviousTargetForHysteresis) {
        List<RebalanceBand> bands = settings.bands().stream()
                .sorted(Comparator.comparing(RebalanceBand::priceFloor))
                .toList();
        if (bands.isEmpty()) {
            return BigDecimal.ZERO;
        }
        int rawIndex = bandIndexForPrice(bands, price);
        BigDecimal rawTarget = bands.get(rawIndex).targetRatio();
        BigDecimal previousTarget = usePreviousTargetForHysteresis && state != null ? state.targetRatio() : null;
        int previousIndex = bandIndexForTarget(bands, previousTarget);
        BigDecimal hysteresis = settings.bandHysteresisRatio() == null
                ? BigDecimal.ZERO
                : settings.bandHysteresisRatio();
        if (previousIndex < 0 || previousIndex == rawIndex || hysteresis.signum() <= 0) {
            return rawTarget;
        }
        if (rawIndex > previousIndex) {
            BigDecimal switchUpPrice = bands.get(rawIndex).priceFloor().multiply(BigDecimal.ONE.add(hysteresis));
            return price.compareTo(switchUpPrice) >= 0 ? rawTarget : bands.get(previousIndex).targetRatio();
        }
        BigDecimal switchDownPrice = bands.get(previousIndex).priceFloor().multiply(BigDecimal.ONE.subtract(hysteresis));
        return price.compareTo(switchDownPrice) < 0 ? rawTarget : bands.get(previousIndex).targetRatio();
    }

    private int bandIndexForPrice(List<RebalanceBand> bands, BigDecimal price) {
        int index = 0;
        for (int i = 0; i < bands.size(); i++) {
            if (price.compareTo(bands.get(i).priceFloor()) >= 0) {
                index = i;
            }
        }
        return index;
    }

    private int bandIndexForTarget(List<RebalanceBand> bands, BigDecimal targetRatio) {
        if (targetRatio == null) {
            return -1;
        }
        for (int i = 0; i < bands.size(); i++) {
            if (bands.get(i).targetRatio().compareTo(targetRatio) == 0) {
                return i;
            }
        }
        return -1;
    }

    private List<BigDecimal> nextSamples(BigDecimal ratio) {
        List<BigDecimal> samples = new ArrayList<>(state.ratioSamples() == null ? List.of() : state.ratioSamples());
        samples.add(ratio);
        int maxSamples = Math.max(1, settings.confirmationSamples());
        while (samples.size() > maxSamples) {
            samples.remove(0);
        }
        return List.copyOf(samples);
    }

    private boolean abruptAssetChange(AccountAssetSnapshot accountSnapshot) {
        if (state == null || state.updatedAt() == null) {
            return false;
        }
        if (state.totalEquityUsdt() == null || state.totalEquityUsdt().abs().compareTo(MIN_COMPARE_VALUE) <= 0) {
            return false;
        }
        return changeRateExceeded(state.totalEquityUsdt(), accountSnapshot.totalEquityUsdt())
                || changeRateExceeded(state.baseBalance(), accountSnapshot.baseWalletBalance());
    }

    private boolean changeRateExceeded(BigDecimal previous, BigDecimal current) {
        if (previous == null || current == null || previous.abs().compareTo(MIN_COMPARE_VALUE) <= 0) {
            return false;
        }
        BigDecimal changeRate = current.subtract(previous).abs().divide(previous.abs(), 8, RoundingMode.HALF_UP);
        return changeRate.compareTo(ABNORMAL_ASSET_CHANGE_THRESHOLD) > 0;
    }

    private BigDecimal average(List<BigDecimal> samples) {
        if (samples == null || samples.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal sum = samples.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return sum.divide(new BigDecimal(samples.size()), 8, RoundingMode.HALF_UP);
    }

    private RebalanceState stateForSnapshot(
            String status,
            MarketSnapshot marketSnapshot,
            AccountAssetSnapshot accountSnapshot,
            BigDecimal targetRatio,
            BigDecimal currentRatio,
            List<BigDecimal> samples,
            String message
    ) {
        return new RebalanceState(
                settings.enabled(),
                settings.symbol(),
                status,
                targetRatio,
                currentRatio,
                accountSnapshot.baseWalletBalance(),
                accountSnapshot.contractPositionQty(),
                accountSnapshot.netBaseQty(),
                accountSnapshot.totalEquityUsdt(),
                marketSnapshot.lastPrice(),
                shouldExposeActiveSide(status) ? cycleEntrySide() : null,
                null,
                null,
                null,
                samples,
                Instant.now(),
                message
        );
    }

    private RebalanceState stateWith(String status, String message) {
        return new RebalanceState(
                settings.enabled(),
                settings.symbol(),
                status,
                state.targetRatio(),
                state.currentRatio(),
                state.baseBalance(),
                state.contractPositionQty(),
                state.netBaseQty(),
                state.totalEquityUsdt(),
                state.lastPrice(),
                state.activeSide(),
                state.activeClientOrderId(),
                state.activeOrderCreatedAt(),
                state.activeOrder(),
                state.ratioSamples(),
                Instant.now(),
                message
        );
    }

    private boolean shouldExposeActiveSide(String status) {
        return "GRID_ACTIVE".equals(status) || "GRID_OPENING".equals(status);
    }

    private void save(RebalanceState nextState) {
        state = nextState;
        stateStore.save(nextState);
    }
}
