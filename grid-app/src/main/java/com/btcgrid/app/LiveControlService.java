package com.btcgrid.app;

import com.btcgrid.bybit.adapter.BybitSdkAccountGateway;
import com.btcgrid.bybit.adapter.BybitSdkFundingFeeQueryGateway;
import com.btcgrid.bybit.adapter.BybitSdkClientFactory;
import com.btcgrid.bybit.adapter.BybitSdkMarketDataGateway;
import com.btcgrid.bybit.adapter.BybitSdkOrderQueryGateway;
import com.btcgrid.bybit.adapter.BybitSdkPrivateStreamGateway;
import com.btcgrid.bybit.adapter.BybitSdkTradeGateway;
import com.btcgrid.common.config.EntryDirection;
import com.btcgrid.common.config.GridStrategyConfig;
import com.btcgrid.common.model.AccountAssetSnapshot;
import com.btcgrid.common.model.BandZone;
import com.btcgrid.common.model.ClientOrderIds;
import com.btcgrid.common.model.FillEvent;
import com.btcgrid.common.model.FundingFeeEvent;
import com.btcgrid.common.indicator.FourHourIndicatorCalculator;
import com.btcgrid.common.model.InstrumentSpec;
import com.btcgrid.common.model.GridState;
import com.btcgrid.common.model.MarketSnapshot;
import com.btcgrid.common.model.OrderIntent;
import com.btcgrid.common.model.OrderStatus;
import com.btcgrid.common.model.OrderType;
import com.btcgrid.common.model.ProductCategory;
import com.btcgrid.common.model.TradeSide;
import com.btcgrid.common.model.WorkingOrder;
import com.btcgrid.ledger.model.StrategyLedgerSnapshot;
import com.btcgrid.ledger.service.InMemoryStrategyLedger;
import com.btcgrid.ledger.service.StrategyLedger;
import com.btcgrid.strategy.model.StrategyRuntimeState;
import com.btcgrid.strategy.model.StrategyStateSnapshot;
import com.btcgrid.strategy.model.GridSafetyState;
import com.btcgrid.strategy.model.QuantityRoundingState;
import com.btcgrid.strategy.service.ClientOrderIdFactory;
import com.btcgrid.strategy.service.GridOrderPlanner;
import com.btcgrid.strategy.service.GridStrategyEngine;
import com.btcgrid.strategy.service.GridTriggerEvaluator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

public class LiveControlService {

    private final GridProperties baseProperties;
    private static final MathContext MATH_CONTEXT = MathContext.DECIMAL64;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final BybitSdkClientFactory clientFactory;
    private final BybitSdkMarketDataGateway resumeMarketDataGateway;
    private final GridStrategyEngine resumeEngine;
    private final StrategyLedger resumeLedger;
    private final Set<String> resumeProcessedExecutionIds;
    private final RuntimeStatusProvider fallbackStatusProvider;
    private final EventLogger eventLogger;
    private final AlertService alertService;
    private final StateStore stateStore;
    private final StatusStore statusStore;
    private final WorkingOrderRegistry fallbackWorkingOrderRegistry;
    private final WorkingOrderRegistry rebalanceWorkingOrderRegistry = new WorkingOrderRegistry();
    private final Object rebalanceFillLock = new Object();
    private final FillStore fillStore;
    private final Map<String, String> orderReasonCache = new ConcurrentHashMap<>();
    private final ExecutorService flattenStopExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "flatten-stop-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicReference<FlattenStopStatus> flattenStopStatus = new AtomicReference<>(FlattenStopStatus.idle());
    private final AtomicBoolean flattenStopLocked = new AtomicBoolean(false);
    private final Path flattenStopLockPath;
    private final Path solContractBollMonitorStatusPath;
    private final RebalanceMonitorStore rebalanceMonitorStore;
    private volatile GridLiveRunner activeRunner;
    private volatile RebalanceLiveRunner activeRebalanceRunner;
    private volatile GridStrategyConfig lastConfig;

    public LiveControlService(
            GridProperties baseProperties,
            BybitSdkClientFactory clientFactory,
            BybitSdkMarketDataGateway resumeMarketDataGateway,
            GridStrategyEngine resumeEngine,
            StrategyLedger resumeLedger,
            Set<String> resumeProcessedExecutionIds,
            RuntimeStatusProvider fallbackStatusProvider,
            EventLogger eventLogger,
            AlertService alertService,
            StateStore stateStore,
            StatusStore statusStore,
            WorkingOrderRegistry fallbackWorkingOrderRegistry,
            FillStore fillStore
    ) {
        this.baseProperties = baseProperties;
        this.clientFactory = clientFactory;
        this.resumeMarketDataGateway = resumeMarketDataGateway;
        this.resumeEngine = resumeEngine;
        this.resumeLedger = resumeLedger;
        this.resumeProcessedExecutionIds = resumeProcessedExecutionIds;
        this.fallbackStatusProvider = fallbackStatusProvider;
        this.eventLogger = eventLogger;
        this.alertService = alertService;
        this.stateStore = stateStore;
        this.statusStore = statusStore;
        this.fallbackWorkingOrderRegistry = fallbackWorkingOrderRegistry;
        this.fillStore = fillStore;
        Path runtimeStatePath = PathResolver.absolutePath(baseProperties.runtimeSettings().stateFilePath());
        this.flattenStopLockPath = Path.of(runtimeStatePath + ".flatten-stop.lock");
        this.solContractBollMonitorStatusPath = runtimeStatePath.resolveSibling("sol-contract-boll-monitor.json");
        this.rebalanceMonitorStore = new RebalanceMonitorStore(
                PathResolver.absolutePath(baseProperties.rebalanceSettings().stateFilePath()));
        this.flattenStopLocked.set(Files.exists(flattenStopLockPath));
        this.lastConfig = baseProperties.strategyConfig();
        finalizeFlatOpenCycleIfNeeded();
        if (!rebalanceMonitorStore.configured()) {
            RebalanceSettings legacySettings = currentRebalanceSettings();
            RebalanceState legacyState = new FileRebalanceStateStore(
                    PathResolver.absolutePath(legacySettings.stateFilePath())).load().orElse(null);
            rebalanceMonitorStore.importLegacyLongBelow(legacySettings, legacyState);
        }
        RebalanceSettings rebalanceSettings = currentRebalanceSettings();
        if (rebalanceSettings.enabled() && !rebalanceStoppedByUser()) {
            startRebalanceRunner(rebalanceSettings);
        }
    }

    public synchronized Map<String, Object> start(StartRequest request) {
        StrategyStateSnapshot previous = stateStore.load().orElse(null);
        if (previous != null && (previous.ledgerSnapshot().netQty().signum() != 0
                || previous.trackedWorkingOrders() != null && previous.trackedWorkingOrders().stream().anyMatch(o -> o.status() == OrderStatus.NEW))) {
            return Map.of("ok", false, "message", "已有持仓或待确认订单，请恢复原策略对账，不能新建策略覆盖恢复状态");
        }
        if (flattenStopLocked.get()) {
            return Map.of("ok", false, "message", "清仓停止锁已启用，请先在页面手动解除锁定");
        }
        if (activeRunner != null && activeRunner.isRunning()) {
            return Map.of("ok", false, "message", "strategy already running");
        }
        if (baseProperties.bybitSdkConfig().apiKey().isBlank() || baseProperties.bybitSdkConfig().apiSecret().isBlank()) {
            return Map.of("ok", false, "message", "missing bybit api key or secret");
        }
        GridStrategyConfig config = request.toConfig(baseProperties.strategyConfig());
        lastConfig = config;
        RebalanceSettings rebalanceSettings = currentRebalanceSettings();
        GridProperties properties = new GridProperties(
                config,
                rebalanceSettings,
                baseProperties.bybitSdkConfig(),
                baseProperties.runtimeSettings(),
                baseProperties.rawProperties()
        );
        BybitSdkMarketDataGateway marketDataGateway = new BybitSdkMarketDataGateway(
                clientFactory,
                config.category(),
                new FourHourIndicatorCalculator(),
                config.emaLength4h(),
                config.bollLength4h(),
                config.bollStdDevMultiplier()
        );
        InstrumentSpec instrumentSpec = marketDataGateway.loadInstrumentSpec(config.symbol());
        StrategyLedger strategyLedger = new InMemoryStrategyLedger(config.symbol());
        GridStrategyEngine engine = new GridStrategyEngine(
                config,
                instrumentSpec,
                strategyLedger,
                new GridTriggerEvaluator(),
                ordinaryGridOrderPlanner(),
                true
        );
        restoreSpotLongInventoryIfEnough(config, strategyLedger, engine, marketDataGateway);
        WorkingOrderRegistry workingOrderRegistry = new WorkingOrderRegistry();
        Set<String> processedExecutionIds = ConcurrentHashMap.newKeySet();
        if (previous != null && previous.ledgerSnapshot().symbol().equalsIgnoreCase(config.symbol())) {
            workingOrderRegistry.replaceAll(previous.trackedWorkingOrders());
            processedExecutionIds.addAll(previous.processedExecutionIds());
        }
        BybitSdkTradeGateway tradeGateway = new BybitSdkTradeGateway(clientFactory, config.category());
        GridLiveRunner runner = new GridLiveRunner(
                properties,
                marketDataGateway,
                new BybitSdkPrivateStreamGateway(properties.bybitSdkConfig()),
                engine,
                strategyLedger,
                new LiveCommandExecutor(
                        tradeGateway,
                        workingOrderRegistry,
                        new RiskGuardService(config),
                        eventLogger,
                        alertService,
                        config.category(),
                        new BybitSdkAccountGateway(clientFactory),
                        this::recordSpotInventoryDepletedCycleEnd
                ),
                new BybitSdkOrderQueryGateway(clientFactory, config.category()),
                new BybitSdkFundingFeeQueryGateway(clientFactory, config.category()),
                stateStore,
                workingOrderRegistry,
                processedExecutionIds,
                eventLogger,
                alertService,
                statusStore,
                this::recordFill,
                this::recordFundingFee,
                null
        );
        runner.requestStopAfterCycle();
        activeRunner = runner;
        try {
            runner.start();
        } catch (RuntimeException e) {
            activeRunner = null;
            try {
                runner.close();
            } catch (RuntimeException closeException) {
                e.addSuppressed(closeException);
            }
            eventLogger.error("live.start.failed", Map.of("symbol", config.symbol(), "message", e.getMessage()));
            alertService.warning("LIVE_START_FAILED", "Live start failed", Map.of("symbol", config.symbol(), "message", e.getMessage()));
            return Map.of("ok", false, "message", e.getMessage());
        }
        return Map.of("ok", true, "message", runner.recoveryStatus(), "symbol", config.symbol());
    }

    public synchronized Map<String, Object> stop() {
        if (activeRunner == null || !activeRunner.isRunning()) {
            return Map.of("ok", false, "message", "strategy not running");
        }
        try {
            activeRunner.stopNow();
            return Map.of("ok", true, "message", "stopped");
        } catch (RuntimeException e) {
            return Map.of("ok", false, "message", e.getMessage(), "recoveryStatus", activeRunner.recoveryStatus());
        }
    }

    private void restoreSpotLongInventoryIfEnough(
            GridStrategyConfig config,
            StrategyLedger strategyLedger,
            GridStrategyEngine engine,
            BybitSdkMarketDataGateway marketDataGateway
    ) {
        if (!config.entryDirection().isSpotLongOnly() || config.category() != ProductCategory.SPOT) {
            return;
        }
        BigDecimal targetInitialQty = config.baseGridQty().multiply(config.maxInitialSteps(), MATH_CONTEXT);
        if (targetInitialQty.signum() <= 0) {
            return;
        }
        CurrentCycleSummary openCycle = fillStore.currentCycle(config.symbol(), Instant.now(), null);
        if (openCycle != null && openCycle.cumulativeQty() != null && openCycle.cumulativeQty().signum() != 0) {
            restoreSpotLongOpenCycle(config, strategyLedger, engine, marketDataGateway, openCycle);
            eventLogger.info("spot.inventory.start.skip", Map.of(
                    "symbol", config.symbol(),
                    "cycleQty", openCycle.cumulativeQty(),
                    "reason", "open cycle already exists"
            ));
            return;
        }
        // Wallet ownership cannot be inferred from its balance in a shared account.
        // A new strategy starts from zero; only its own confirmed fills create inventory.
    }

    private void restoreSpotLongOpenCycle(
            GridStrategyConfig config,
            StrategyLedger strategyLedger,
            GridStrategyEngine engine,
            BybitSdkMarketDataGateway marketDataGateway,
            CurrentCycleSummary openCycle
    ) {
        MarketSnapshot marketSnapshot = marketDataGateway.latestSnapshot(config.symbol());
        BigDecimal avgEntryPrice = openCycle.cumulativeQty().signum() == 0
                ? BigDecimal.ZERO
                : openCycle.cumulativeValue().divide(openCycle.cumulativeQty(), MATH_CONTEXT).abs();
        BigDecimal referencePrice = marketSnapshot.markPrice().signum() > 0
                ? marketSnapshot.markPrice()
                : marketSnapshot.lastPrice();
        BigDecimal floatingPnl = openCycle.cumulativeQty()
                .multiply(referencePrice.subtract(avgEntryPrice, MATH_CONTEXT), MATH_CONTEXT);
        strategyLedger.restore(new StrategyLedgerSnapshot(
                config.symbol(),
                openCycle.cumulativeQty(),
                avgEntryPrice,
                BigDecimal.ZERO,
                floatingPnl,
                BigDecimal.ZERO,
                openCycle.latestFillPrice(),
                openCycle.cumulativeQty().signum() >= 0 ? TradeSide.BUY : TradeSide.SELL,
                BandZone.INSIDE_BAND,
                openCycle.buyCount(),
                openCycle.sellCount(),
                com.btcgrid.common.model.InventoryMode.NORMAL,
                Instant.now()
        ));
        engine.restoreRuntimeState(new StrategyRuntimeState(GridState.WAITING_TRIGGER, null, Instant.EPOCH));
    }

    public synchronized Map<String, Object> flattenAndStop() {
        FlattenStopStatus current = flattenStopStatus.get();
        if (current.running()) return Map.of("ok", true, "message", "平仓并停止正在执行", "flattenStop", current);
        if (activeRunner == null || !activeRunner.isRunning()) {
            StrategyStateSnapshot saved = stateStore.load().orElse(null);
            if (saved == null || saved.safetyState() == null || !saved.safetyState().stopRequested()) {
                return Map.of("ok", false, "message", "没有可安全恢复的停止任务；禁止按钱包余额清仓，请先核对策略账本");
            }
            Map<String, Object> resumed = resume();
            if (!Boolean.TRUE.equals(resumed.get("ok"))) return resumed;
        }
        try {
            activeRunner.requestStopForFlatten();
            persistFlattenStopLock();
        }
        catch (RuntimeException e) { return Map.of("ok", false, "message", e.getMessage()); }
        GridLiveRunner runner = activeRunner;
        FlattenStopStatus submitted = FlattenStopStatus.running(Instant.now(), "撤单、成交对账及策略持仓清仓任务已提交");
        flattenStopStatus.set(submitted);
        flattenStopExecutor.submit(() -> runFlattenAndStop(runner, submitted.startedAt()));
        return Map.of("ok", true, "message", "平仓并停止已提交，后台执行中", "flattenStop", submitted);
    }

    public synchronized Map<String, Object> resume() {
        StrategyStateSnapshot saved = stateStore.load().orElse(null);
        boolean monitoringStop = saved != null && saved.safetyState() != null && saved.safetyState().stopRequested();
        if (flattenStopLocked.get() && !monitoringStop) {
            return Map.of("ok", false, "message", "清仓停止锁已启用，请先在页面手动解除锁定");
        }
        if (activeRunner != null && activeRunner.isRunning()) {
            return Map.of("ok", false, "message", "strategy already running");
        }
        if (baseProperties.bybitSdkConfig().apiKey().isBlank() || baseProperties.bybitSdkConfig().apiSecret().isBlank()) {
            return Map.of("ok", false, "message", "missing bybit api key or secret");
        }
        RecoveryState restored = new RecoveryBootstrap(stateStore, eventLogger).restore(resumeEngine, resumeLedger);
        fallbackWorkingOrderRegistry.replaceAll(restored.trackedWorkingOrders());
        resumeProcessedExecutionIds.clear();
        resumeProcessedExecutionIds.addAll(restored.processedExecutionIds());
        RuntimeStatusSnapshot snapshot = fallbackStatusProvider.snapshot();
        if (!monitoringStop && !canResume(snapshot)) {
            return Map.of("ok", false, "message", "no resumable strategy state");
        }
        GridStrategyConfig config = resumeEngine.config();
        lastConfig = config;
        InstrumentSpec instrumentSpec = resumeMarketDataGateway.loadInstrumentSpec(config.symbol());
        GridStrategyEngine liveResumeEngine = new GridStrategyEngine(
                config,
                instrumentSpec,
                resumeLedger,
                new GridTriggerEvaluator(),
                ordinaryGridOrderPlanner(),
                false
        );
        liveResumeEngine.restore(resumeEngine.runtimeState(), resumeEngine.activeSpacing());
        BybitSdkTradeGateway tradeGateway = new BybitSdkTradeGateway(clientFactory, config.category());
        RebalanceSettings rebalanceSettings = currentRebalanceSettings();
        GridProperties properties = new GridProperties(
                config,
                rebalanceSettings,
                baseProperties.bybitSdkConfig(),
                baseProperties.runtimeSettings(),
                baseProperties.rawProperties()
        );
        GridLiveRunner runner = new GridLiveRunner(
                properties,
                resumeMarketDataGateway,
                new BybitSdkPrivateStreamGateway(properties.bybitSdkConfig()),
                liveResumeEngine,
                resumeLedger,
                new LiveCommandExecutor(
                        tradeGateway,
                        fallbackWorkingOrderRegistry,
                        new RiskGuardService(config),
                        eventLogger,
                        alertService,
                        config.category(),
                        new BybitSdkAccountGateway(clientFactory),
                        this::recordSpotInventoryDepletedCycleEnd
                ),
                new BybitSdkOrderQueryGateway(clientFactory, config.category()),
                new BybitSdkFundingFeeQueryGateway(clientFactory, config.category()),
                stateStore,
                fallbackWorkingOrderRegistry,
                resumeProcessedExecutionIds,
                eventLogger,
                alertService,
                statusStore,
                this::recordFill,
                this::recordFundingFee,
                null
        );
        runner.requestStopAfterCycle();
        activeRunner = runner;
        try {
            runner.start();
        } catch (RuntimeException e) {
            activeRunner = null;
            try {
                runner.close();
            } catch (RuntimeException closeException) {
                e.addSuppressed(closeException);
            }
            eventLogger.error("live.resume.failed", Map.of("symbol", config.symbol(), "message", e.getMessage()));
            alertService.warning("LIVE_RESUME_FAILED", "Live resume failed", Map.of("symbol", config.symbol(), "message", e.getMessage()));
            return Map.of("ok", false, "message", e.getMessage());
        }
        return Map.of("ok", true, "message", runner.recoveryStatus(), "symbol", config.symbol(), "state", liveResumeEngine.runtimeState().state().name());
    }

    public synchronized Map<String, Object> cancelOrder(CancelOrderRequest request) {
        String clientOrderId = request == null ? "" : request.clientOrderId();
        if (clientOrderId == null || clientOrderId.isBlank()) {
            return Map.of("ok", false, "message", "missing clientOrderId");
        }
        final String ownedClientOrderId = clientOrderId.trim();
        clientOrderId = ownedClientOrderId;

        if (RebalanceService.isRebalanceClientOrder(ownedClientOrderId)) {
            return cancelRebalanceOrder(ownedClientOrderId, request.symbol());
        }

        GridLiveRunner runner = activeRunner;
        if (runner != null && runner.isRunning()) {
            String symbol = symbolFor(clientOrderId, request.symbol(), runner.snapshot());
            List<String> failures = runner.cancelOrder(symbol, clientOrderId);
            return failures.isEmpty()
                    ? Map.of("ok", true, "message", "cancel submitted", "clientOrderId", clientOrderId)
                    : Map.of("ok", false, "message", failures.get(0), "clientOrderId", clientOrderId);
        }

        if (baseProperties.bybitSdkConfig().apiKey().isBlank() || baseProperties.bybitSdkConfig().apiSecret().isBlank()) {
            return Map.of("ok", false, "message", "missing bybit api key or secret");
        }

        StrategyStateSnapshot saved = stateStore.load().orElse(null);
        if (saved == null || fallbackWorkingOrderRegistry.snapshot().stream().noneMatch(o -> o.clientOrderId().equals(ownedClientOrderId))) {
            return Map.of("ok", false, "message", "订单归属或恢复记录缺失，禁止盲目撤单");
        }
        fallbackWorkingOrderRegistry.markCancelPending(clientOrderId, Instant.now());
        GridSafetyState old = saved.safetyState();
        stateStore.save(new StrategyStateSnapshot(saved.ledgerSnapshot(), saved.runtimeState(), saved.activeSpacing(),
                saved.processedExecutionIds(), List.copyOf(fallbackWorkingOrderRegistry.snapshot()), saved.cycleConfig(),
                new GridSafetyState(true, old == null ? null : old.flattenClientOrderId(), old == null ? null : old.executionsThrough(),
                        old != null && old.ledgerTrusted(), old == null ? Map.of() : old.accountedExecutionQty())));
        Map<String, Object> resumed = resume();
        if (!Boolean.TRUE.equals(resumed.get("ok"))) return resumed;
        List<String> failures = activeRunner.cancelOrder(symbolFor(clientOrderId, request.symbol(), fallbackStatusProvider.snapshot()), clientOrderId);
        return Map.of("ok", failures.isEmpty(), "message", failures.isEmpty()
                ? "撤单请求已提交，保留监控等待终态" : String.join("; ", failures), "clientOrderId", clientOrderId);
    }

    public RuntimeStatusSnapshot snapshot() {
        GridLiveRunner runner = activeRunner;
        return runner != null ? runner.snapshot() : fallbackStatusProvider.snapshot();
    }

    public Map<String, Object> controlState() {
        GridLiveRunner runner = activeRunner;
        RuntimeStatusSnapshot snapshot = snapshot();
        return Map.of(
                "running", runner != null && runner.isRunning(),
                "rebalanceRunning", activeRebalanceRunner != null && activeRebalanceRunner.isRunning(),
                "canResume", (runner == null || !runner.isRunning()) && canResume(snapshot),
                "stopAfterCycle", runner != null && runner.isStopAfterCycleRequested(),
                "recoveryStatus", runner == null ? "stopped" : runner.recoveryStatus(),
                "flattenStopLocked", flattenStopLocked.get(),
                "flattenStop", flattenStopStatus.get(),
                "profitSizingPolicy", Map.of(
                        "lossAddTriggerRate", gridLossAddTriggerRate()
                ),
                "config", lastConfig
        );
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> solContractBollMonitorState() {
        if (!Files.exists(solContractBollMonitorStatusPath)) {
            return Map.of(
                    "enabled", false,
                    "state", "NOT_CONFIGURED",
                    "message", "15分钟布林自动监控尚未运行"
            );
        }
        try {
            return OBJECT_MAPPER.readValue(Files.readString(solContractBollMonitorStatusPath), Map.class);
        } catch (IOException e) {
            return Map.of(
                    "enabled", false,
                    "state", "ERROR",
                    "message", "读取自动监控状态失败: " + e.getMessage()
            );
        }
    }

    private void recordSpotInventoryDepletedCycleEnd(
            String symbol,
            String clientOrderId,
            StrategyLedgerSnapshot ledgerSnapshot
    ) {
        recordSpotCycleEnd(symbol, "spot inventory depleted");
        eventLogger.warn("spot.inventory.depleted", Map.of(
                "symbol", symbol == null ? "" : symbol,
                "clientOrderId", clientOrderId == null ? "" : clientOrderId,
                "netQty", ledgerSnapshot == null ? BigDecimal.ZERO : ledgerSnapshot.netQty()
        ));
        alertService.warning("SPOT_INVENTORY_DEPLETED", "Spot inventory is insufficient; stopping grid", Map.of(
                "symbol", symbol == null ? "" : symbol,
                "clientOrderId", clientOrderId == null ? "" : clientOrderId
        ));
        GridLiveRunner runner = activeRunner;
        if (runner != null && runner.isRunning()) {
            runner.stopNow();
        }
    }

    private void recordSpotCycleEnd(String symbol, String reason) {
        recordSpotCycleEnd(symbol, reason, Instant.now());
    }

    private void recordSpotCycleEnd(String symbol, String reason, Instant endTime) {
        if (symbol == null || symbol.isBlank()) {
            return;
        }
        List<FillRecord> fills = fillStore.currentCycleFills(symbol);
        if (fills.isEmpty()) {
            return;
        }
        Instant now = endTime == null ? Instant.now() : endTime;
        FillRecord first = fills.get(0);
        FillRecord last = fills.get(fills.size() - 1);
        BigDecimal price = last.price() == null ? BigDecimal.ZERO : last.price();
        BigDecimal totalPnl = cumulativeProfit(last.cumulativeQty(), last.cumulativeValue(), last.cumulativeFee(), price);
        String executionId = "CYCLE_END_" + last.clientOrderId() + "_" + now.toEpochMilli();
        fillStore.save(new FillRecord(
                now,
                symbol.trim().toUpperCase(),
                "CYCLE_END",
                BigDecimal.ZERO,
                price,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                last.feeCurrency() == null || last.feeCurrency().isBlank() ? "USDT" : last.feeCurrency(),
                last.cumulativeQty(),
                last.cumulativeValue(),
                last.cumulativeFee(),
                last.netQty(),
                last.avgEntryPrice(),
                last.realizedPnl(),
                BigDecimal.ZERO,
                totalPnl,
                "CYCLE_END_" + last.clientOrderId(),
                executionId,
                configJson(lastConfig)
        ));
        eventLogger.info("cycle.end", Map.of(
                "symbol", symbol.trim().toUpperCase(),
                "reason", reason == null ? "" : reason,
                "executionId", executionId,
                "totalPnl", totalPnl,
                "startPrice", first.price(),
                "durationSeconds", Duration.between(first.time(), now).toSeconds(),
                "buyCount", countSide(fills, "BUY"),
                "sellCount", countSide(fills, "SELL")
        ));
    }

    public List<WorkingOrder> rebalanceOrders() {
        return rebalanceWorkingOrderRegistry.snapshot().stream()
                .sorted(Comparator.comparing(WorkingOrder::updatedAt).reversed())
                .toList();
    }

    public List<FillRecord> rebalanceFills() {
        return fillStore.currentCycleFills(rebalanceLedgerSymbol(currentRebalanceSettings().symbol()));
    }

    public CurrentCycleFillPage rebalanceFillsPage(int limit, int offset) {
        return rebalanceFillsPage(limit, offset, "");
    }

    public CurrentCycleFillPage rebalanceFillsPage(int limit, int offset, String price) {
        int normalizedLimit = normalizePageLimit(limit);
        int normalizedOffset = Math.max(0, offset);
        RebalancePriceBucket priceBucket = rebalancePriceBucket(price);
        return fillStore.currentCycleFillsPage(
                rebalanceLedgerSymbol(currentRebalanceSettings().symbol()),
                normalizedLimit,
                normalizedOffset,
                priceBucket == null ? null : priceBucket.minInclusive(),
                priceBucket == null ? null : priceBucket.maxExclusive(),
                true
        );
    }

    static RebalancePriceBucket rebalancePriceBucket(String price) {
        if (price == null || price.isBlank()) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(price.trim());
            BigDecimal minInclusive = value
                    .divide(BigDecimal.TEN, 0, java.math.RoundingMode.FLOOR)
                    .multiply(BigDecimal.TEN);
            return new RebalancePriceBucket(minInclusive, minInclusive.add(BigDecimal.TEN));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    record RebalancePriceBucket(BigDecimal minInclusive, BigDecimal maxExclusive) {
    }

    private static BigDecimal parsePriceFilter(String price) {
        if (price == null || price.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(price.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public FundingFeePage rebalanceFundingFeesPage(int limit, int offset) {
        return fillStore.currentCycleFundingFeesPage(
                rebalanceLedgerSymbol(currentRebalanceSettings().symbol()),
                normalizePageLimit(limit),
                Math.max(0, offset)
        );
    }

    public List<Map<String, Object>> rebalanceCycles() {
        return rebalanceCyclesPage(200, 0).items();
    }

    public RebalanceCyclesPage rebalanceCyclesPage(int limit, int offset) {
        Map<String, String> reasons = rebalanceCycleEndReasons();
        int normalizedLimit = normalizePageLimit(limit);
        int normalizedOffset = Math.max(0, offset);
        List<FillRecord> cycleEnds = fillStore.recentCycles(
                rebalanceLedgerSymbol(currentRebalanceSettings().symbol()),
                Integer.MAX_VALUE,
                0
        );
        List<Map<String, Object>> rows = cycleEnds.stream()
                .skip(normalizedOffset)
                .limit((long) normalizedLimit + 1)
                .map(cycleEnd -> rebalanceCycleRow(cycleEnd, reasons.get(cycleEnd.executionId())))
                .toList();
        boolean hasMore = rows.size() > normalizedLimit;
        return new RebalanceCyclesPage(
                hasMore ? rows.subList(0, normalizedLimit) : rows,
                normalizedLimit,
                normalizedOffset,
                hasMore,
                cycleEnds.size(),
                rebalanceCycleSummary(cycleEnds)
        );
    }

    private Map<String, Object> rebalanceCycleSummary(List<FillRecord> cycleEnds) {
        long buyCount = 0;
        long sellCount = 0;
        long durationSeconds = 0;
        BigDecimal totalPnl = BigDecimal.ZERO;
        String symbol = "";
        for (FillRecord cycleEnd : cycleEnds) {
            if (symbol.isBlank() && cycleEnd.symbol() != null) {
                symbol = cycleEnd.symbol();
            }
            totalPnl = totalPnl.add(
                    cycleEnd.totalPnlAtFill() == null ? BigDecimal.ZERO : cycleEnd.totalPnlAtFill(),
                    MATH_CONTEXT
            );
            Map<String, Object> metadata = cycleMetadata(cycleEnd);
            if (!metadata.containsKey("buyCount")
                    || !metadata.containsKey("sellCount")
                    || !metadata.containsKey("durationSeconds")) {
                metadata = rebalanceCycleRow(cycleEnd, null);
            }
            buyCount += longValue(metadata.get("buyCount"));
            sellCount += longValue(metadata.get("sellCount"));
            durationSeconds += longValue(metadata.get("durationSeconds"));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("symbol", symbol);
        summary.put("cycleCount", cycleEnds.size());
        summary.put("buyCount", buyCount);
        summary.put("sellCount", sellCount);
        summary.put("durationSeconds", durationSeconds);
        summary.put("totalPnl", totalPnl);
        return summary;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> cycleMetadata(FillRecord cycleEnd) {
        if (cycleEnd == null || cycleEnd.configJson() == null || cycleEnd.configJson().isBlank()) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(cycleEnd.configJson(), Map.class);
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return new BigDecimal(String.valueOf(value)).longValue();
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public List<FillRecord> rebalanceCycleFills(String cycleExecutionId) {
        return fillStore.cycleFills(cycleExecutionId);
    }

    public CurrentCycleSummary rebalanceCurrentCycle() {
        RebalanceSettings settings = currentRebalanceSettings();
        BigDecimal markPrice = null;
        try {
            markPrice = BybitSdkMarketDataGateway.latestQuote(clientFactory, settings.category(), settings.symbol()).markPrice();
        } catch (RuntimeException ignored) {
            // Use latest fill price when live market data is temporarily unavailable.
        }
        return fillStore.currentCycle(rebalanceLedgerSymbol(settings.symbol()), Instant.now(), markPrice);
    }

    public List<Map<String, Object>> rebalanceHistory() {
        Path path = PathResolver.absolutePath(baseProperties.runtimeSettings().logFilePath());
        if (!Files.exists(path)) {
            return List.of();
        }
        List<Map<String, Object>> history = new ArrayList<>();
        try (var lines = Files.lines(path)) {
            lines.forEach(line -> appendRebalanceHistory(line, history));
        } catch (java.io.IOException e) {
            eventLogger.warn("rebalance.history.load.failed", Map.of("path", path.toString(), "message", e.getMessage()));
            return List.of();
        }
        return history.stream()
                .sorted((left, right) -> Double.compare(number(right.get("ts")), number(left.get("ts"))))
                .limit(200)
                .toList();
    }

    @SuppressWarnings("unchecked")
    private void appendRebalanceHistory(String line, List<Map<String, Object>> history) {
        if (line == null || !line.contains(RebalanceService.CLIENT_ORDER_PREFIX)) {
            return;
        }
        try {
            Map<String, Object> event = OBJECT_MAPPER.readValue(line, Map.class);
            Object payloadValue = event.get("payload");
            if (!(payloadValue instanceof Map<?, ?> rawPayload)) {
                return;
            }
            Map<String, Object> payload = (Map<String, Object>) rawPayload;
            String eventName = string(event.get("event"));
            String clientOrderId = string(payload.get("clientOrderId"));
            if (!RebalanceService.isRebalanceClientOrder(clientOrderId)) {
                return;
            }
            if (!("command.place".equals(eventName)
                    || "command.cancel".equals(eventName)
                    || "rebalance.fill.received".equals(eventName))) {
                return;
            }
            history.add(Map.ofEntries(
                    Map.entry("ts", event.getOrDefault("ts", 0)),
                    Map.entry("event", eventName),
                    Map.entry("symbol", string(payload.get("symbol"))),
                    Map.entry("side", string(payload.get("side"))),
                    Map.entry("qty", payload.getOrDefault("qty", "")),
                    Map.entry("price", payload.getOrDefault("price", "")),
                    Map.entry("clientOrderId", clientOrderId),
                    Map.entry("exchangeOrderId", string(payload.get("exchangeOrderId"))),
                    Map.entry("executionId", string(payload.get("executionId"))),
                    Map.entry("reason", string(payload.get("reason")))
            ));
        } catch (RuntimeException | java.io.IOException ignored) {
            // Ignore malformed legacy log lines; history is best-effort.
        }
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (RuntimeException e) {
            return 0D;
        }
    }

    private GridOrderPlanner ordinaryGridOrderPlanner() {
        return new GridOrderPlanner(
                new ClientOrderIdFactory(),
                new BigDecimal(baseProperties.rawProperties().getProperty("grid.profitable-reduce-side-multiplier", "1.10").trim()),
                (market, ledger, orderPrice, orderQty) -> GridApplication.afterEstimatedOrderFee(
                        currentCycleMarketPnl(market, orderPrice),
                        orderPrice,
                        orderQty,
                        profitSizingEstimatedFeeRate()
                ).signum() > 0,
                (market, ledger, orderPrice, orderQty) -> GridApplication.currentCycleLossRateAfterEstimatedFee(
                        fillStore,
                        market,
                        orderPrice,
                        orderQty,
                        profitSizingEstimatedFeeRate()
                ).compareTo(gridLossAddTriggerRate().negate()) < 0,
                fillStore::profitSizingState
        );
    }

    private BigDecimal currentCycleMarketPnl(com.btcgrid.common.model.MarketSnapshot marketSnapshot, BigDecimal price) {
        if (marketSnapshot == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal pnlPrice = price == null || price.signum() <= 0 ? marketSnapshot.markPrice() : price;
        CurrentCycleSummary cycle = fillStore.currentCycle(marketSnapshot.symbol(), Instant.now(), pnlPrice);
        return cycle == null || cycle.markPricePnl() == null ? BigDecimal.ZERO : cycle.markPricePnl();
    }

    public Map<String, Object> rebalanceConfig() {
        return Map.of(
                "ok", true,
                "config", currentRebalanceConfig(),
                "profitSizingPolicy", Map.of(
                        "lossAddTriggerRate", rebalanceLossAddTriggerRate(),
                        "permanentReduceTargetQty", rebalancePermanentReduceTarget(
                                currentRebalanceSettings().symbol()
                        ),
                        "permanentReduceCycleStartMillis", baseProperties.rawProperties()
                                .getProperty(
                                        "rebalance.permanent-profit-reduce-cycle-start-millis",
                                        "0"
                                )
                )
        );
    }

    public Map<String, Object> rebalanceMonitors() {
        Object active = rebalanceMonitorStore.activeCurrentRule().<Object>map(rule -> rule).orElseGet(Map::of);
        Object activeSnapshot = rebalanceMonitorStore.active().<Object>map(rule -> rule).orElseGet(Map::of);
        RebalanceLiveRunner runner = activeRebalanceRunner;
        return Map.of("ok", true, "configured", rebalanceMonitorStore.configured(),
                "rules", rebalanceMonitorStore.rules(), "active", active,
                "activeSnapshot", activeSnapshot,
                "bands", runner != null && runner.isRunning() ? runner.currentMonitorBands() : Map.of());
    }

    public synchronized Map<String, Object> saveRebalanceMonitors(List<RebalanceMonitorRule> requested) {
        try {
            List<RebalanceMonitorRule> saved = rebalanceMonitorStore.save(requested);
            if ((activeRebalanceRunner == null || !activeRebalanceRunner.isRunning()) && !rebalanceStoppedByUser()) {
                startRebalanceRunner(currentRebalanceSettings());
            }
            return Map.of("ok", true, "rules", saved,
                    "message", "监控配置已保存；按列表顺序匹配，同一时间只运行一个 Cycle");
        } catch (RuntimeException e) {
            return Map.of("ok", false, "message", e.getMessage() == null ? "保存失败" : e.getMessage());
        }
    }

    public Map<String, Object> rebalanceState() {
        String reserveUid = "";
        try {
            RebalanceSettings settings = currentRebalanceSettings();
            var marketSnapshot = BybitSdkMarketDataGateway.latestQuote(clientFactory, settings.category(), settings.symbol());
            var accounts = new BybitSdkAccountGateway(clientFactory).rebalanceAccounts(
                    settings.accountType(),
                    settings.baseCoin(),
                    settings.quoteCoin(),
                    settings.category(),
                    settings.symbol()
            );
            reserveUid = accounts.reserveSubaccountUid();
            var accountSnapshot = accounts.ratio();
            if (accountSnapshot == null) {
                throw new IllegalStateException(accounts.reserveIssue());
            }
            BigDecimal currentRatio = accountSnapshot.totalEquityUsdt().signum() <= 0
                    ? BigDecimal.ZERO
                    : accountSnapshot.baseValue(marketSnapshot.lastPrice()).divide(accountSnapshot.totalEquityUsdt(), 8, java.math.RoundingMode.HALF_UP);
            RebalanceState savedState = new FileRebalanceStateStore(PathResolver.absolutePath(settings.stateFilePath()))
                    .load()
                    .orElse(null);
            boolean runningState = savedState != null
                    && savedState.status() != null
                    && !savedState.status().isBlank()
                    && !"DISABLED".equals(savedState.status())
                    && !"PREVIEW".equals(savedState.status())
                    && !"STOPPED_BY_USER".equals(savedState.status());
            boolean stoppedByUser = savedState != null && "STOPPED_BY_USER".equals(savedState.status());
            BigDecimal targetRatio = (runningState || stoppedByUser) && savedState.targetRatio() != null
                    ? savedState.targetRatio()
                    : rebalanceTargetRatio(settings, marketSnapshot.lastPrice());
            RebalanceState state = new RebalanceState(
                    settings.enabled(),
                    settings.symbol(),
                    stoppedByUser ? "STOPPED_BY_USER" : (runningState ? savedState.status() : (settings.enabled() ? "PREVIEW" : "DISABLED")),
                    targetRatio,
                    currentRatio,
                    accountSnapshot.baseWalletBalance(),
                    accountSnapshot.contractPositionQty(),
                    accountSnapshot.netBaseQty(),
                    accountSnapshot.totalEquityUsdt(),
                    marketSnapshot.lastPrice(),
                    runningState ? savedState.activeSide() : null,
                    runningState ? savedState.activeClientOrderId() : null,
                    runningState ? savedState.activeOrderCreatedAt() : null,
                    runningState ? savedState.activeOrder() : null,
                    runningState && savedState.ratioSamples() != null ? savedState.ratioSamples() : List.of(currentRatio),
                    Instant.now(),
                    stoppedByUser ? savedState.message() : (runningState ? savedState.message() : "preview from wallet and position")
            );
            Map<String, Object> result = rebalanceStatePayload(state);
            if (!reserveUid.isEmpty()) {
                AccountAssetSnapshot trading = accounts.trading();
                result.put("reserveSubaccountUid", reserveUid);
                result.put("mainEquityUsdt", trading.totalEquityUsdt());
                result.put("reserveEquityUsdt", accountSnapshot.totalEquityUsdt().subtract(trading.totalEquityUsdt()));
                result.put("mainBaseBalance", trading.baseWalletBalance());
                result.put("reserveBaseBalance", accountSnapshot.baseWalletBalance().subtract(trading.baseWalletBalance()));
                result.put("assetSnapshotFresh", true);
            }
            return result;
        } catch (RuntimeException e) {
            eventLogger.warn("rebalance.state.preview.failed", Map.of("message", e.getMessage()));
        }
        Map<String, Object> result = new FileRebalanceStateStore(PathResolver.absolutePath(baseProperties.rebalanceSettings().stateFilePath()))
                .load()
                .map(this::rebalanceStatePayload)
                .orElseGet(() -> rebalanceStatePayload(RebalanceState.initial(
                        baseProperties.rebalanceSettings().enabled(), baseProperties.rebalanceSettings().symbol())));
        if (!reserveUid.isEmpty()) result.put("reserveSubaccountUid", reserveUid);
        result.put("assetSnapshotFresh", false);
        return result;
    }

    public BigDecimal rebalanceLastPrice() {
        RebalanceSettings settings = currentRebalanceSettings();
        try {
            return BybitSdkMarketDataGateway.latestQuote(clientFactory, settings.category(), settings.symbol()).lastPrice();
        } catch (RuntimeException e) {
            return currentRebalanceState().lastPrice();
        }
    }

    private Map<String, Object> rebalanceStatePayload(RebalanceState state) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("state", state);
        result.put("gridReferencePrice", activeRebalanceRunner == null ? null : activeRebalanceRunner.gridReferencePrice());
        RebalanceCycleContinuation resumed=fillStore.latestContinuation(rebalanceLedgerSymbol(state.symbol()));
        List<FillRecord> active=fillStore.currentCycleFills(rebalanceLedgerSymbol(state.symbol()));
        if(resumed!=null && !active.isEmpty() && resumed.cycleStartedAt().equals(active.get(0).time())) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("endExecutionId", resumed.endExecutionId());
            details.put("endedAt", resumed.pausedAt());
            details.put("startedAt", resumed.cycleStartedAt());
            details.put("baseGridQty", resumed.baseGridQty());
            details.put("targetRatio", resumed.targetRatio());
            result.put("continuation", details);
        }
        return result;
    }

    private BigDecimal rebalanceTargetRatio(RebalanceSettings settings, BigDecimal price) {
        return settings.bands().stream()
                .sorted(Comparator.comparing(RebalanceBand::priceFloor))
                .filter(band -> price.compareTo(band.priceFloor()) >= 0)
                .reduce((left, right) -> right)
                .or(() -> settings.bands().stream().min(Comparator.comparing(RebalanceBand::priceFloor)))
                .map(RebalanceBand::targetRatio)
                .orElse(BigDecimal.ZERO);
    }

    private RebalanceState currentRebalanceState() {
        RebalanceSettings settings = currentRebalanceSettings();
        return new FileRebalanceStateStore(PathResolver.absolutePath(settings.stateFilePath()))
                .load()
                .orElseGet(() -> RebalanceState.initial(settings.enabled(), settings.symbol()));
    }

    private RebalanceConfigRequest currentRebalanceConfig() {
        Path path = PathResolver.absolutePath(baseProperties.rebalanceSettings().configFilePath());
        if (!Files.exists(path)) {
            return RebalanceConfigRequest.from(baseProperties.rebalanceSettings());
        }
        try (java.io.InputStream inputStream = Files.newInputStream(path)) {
            Properties properties = new Properties();
            properties.load(inputStream);
            RebalanceConfigRequest defaults = RebalanceConfigRequest.from(baseProperties.rebalanceSettings());
            return new RebalanceConfigRequest(
                    Boolean.parseBoolean(properties.getProperty("rebalance.enabled", String.valueOf(defaults.enabled()))),
                    properties.getProperty("rebalance.mode", defaults.mode()),
                    properties.getProperty("rebalance.auto-min-total-btc", defaults.autoMinTotalBtc()),
                    properties.getProperty("rebalance.auto-base-grid-qty", defaults.autoBaseGridQty()),
                    properties.getProperty("rebalance.auto-initial-steps", defaults.autoInitialSteps()),
                    properties.getProperty("rebalance.category", defaults.category()),
                    properties.getProperty("rebalance.symbol", defaults.symbol()),
                    properties.getProperty("rebalance.account-type", defaults.accountType()),
                    properties.getProperty("rebalance.base-coin", defaults.baseCoin()),
                    properties.getProperty("rebalance.quote-coin", defaults.quoteCoin()),
                    properties.getProperty("rebalance.price-targets", defaults.priceTargets()),
                    properties.getProperty("rebalance.ratio-threshold", defaults.ratioThreshold()),
                    properties.getProperty("rebalance.base-grid-spacing", defaults.baseGridSpacing()),
                    properties.getProperty("rebalance.grid-requote-shrink-factor", defaults.gridRequoteShrinkFactor()),
                    properties.getProperty("rebalance.base-grid-qty", defaults.baseGridQty()),
                    properties.getProperty("rebalance.max-initial-steps", defaults.maxInitialSteps()),
                    properties.getProperty("rebalance.max-order-qty", defaults.maxOrderQty()),
                    properties.getProperty("rebalance.max-inventory-qty", defaults.maxInventoryQty()),
                    properties.getProperty("rebalance.price-offset-ratio", defaults.priceOffsetRatio()),
                    properties.getProperty("rebalance.band-hysteresis-ratio", defaults.bandHysteresisRatio()),
                    properties.getProperty("rebalance.order-ttl-minutes", defaults.orderTtlMinutes()),
                    properties.getProperty("rebalance.confirmation-samples", defaults.confirmationSamples()),
                    defaults.configFilePath(),
                    defaults.stateFilePath()
            ).normalized();
        } catch (java.io.IOException | RuntimeException e) {
            eventLogger.warn("rebalance.config.load.failed", Map.of("path", path.toString(), "message", e.getMessage()));
            return RebalanceConfigRequest.from(baseProperties.rebalanceSettings());
        }
    }

    private RebalanceSettings currentRebalanceSettings() {
        RebalanceConfigRequest config = currentRebalanceConfig();
        return new RebalanceSettings(
                config.enabled() || rebalanceMonitorStore.configured(),
                RebalanceMode.fromConfig(config.mode()),
                new BigDecimal(config.autoMinTotalBtc()),
                new BigDecimal(config.autoBaseGridQty()),
                new BigDecimal(config.autoInitialSteps()),
                ProductCategory.fromConfig(config.category()),
                config.symbol(),
                config.accountType(),
                config.baseCoin(),
                config.quoteCoin(),
                parseRebalanceBands(config.priceTargets()),
                new BigDecimal(config.ratioThreshold()),
                new BigDecimal(config.baseGridSpacing()),
                new BigDecimal(config.gridRequoteShrinkFactor()),
                new BigDecimal(config.baseGridQty()),
                new BigDecimal(config.maxInitialSteps()),
                new BigDecimal(config.maxOrderQty()),
                new BigDecimal(config.maxInventoryQty()),
                new BigDecimal(config.priceOffsetRatio()),
                new BigDecimal(config.bandHysteresisRatio()),
                Duration.ofMinutes(Long.parseLong(config.orderTtlMinutes())),
                Integer.parseInt(config.confirmationSamples()),
                config.configFilePath(),
                config.stateFilePath()
        );
    }

    private RebalanceService buildRebalanceService(
            RebalanceSettings settings,
            WorkingOrderRegistry workingOrderRegistry
    ) {
        BybitSdkMarketDataGateway rebalanceMarketDataGateway = new BybitSdkMarketDataGateway(
                clientFactory,
                settings.category(),
                new FourHourIndicatorCalculator(),
                baseProperties.strategyConfig().emaLength4h(),
                baseProperties.strategyConfig().bollLength4h(),
                baseProperties.strategyConfig().bollStdDevMultiplier()
        );
        RebalanceService service = new RebalanceService(
                settings,
                rebalanceMarketDataGateway,
                new BybitSdkAccountGateway(clientFactory),
                new BybitSdkTradeGateway(clientFactory, settings.category()),
                workingOrderRegistry,
                new FileRebalanceStateStore(PathResolver.absolutePath(settings.stateFilePath())),
                eventLogger,
                alertService,
                reason -> recordRebalanceCycleEnd(settings.symbol(), reason),
                rebalanceGridOrderPlanner(settings)
        );
        service.configureMonitorStore(rebalanceMonitorStore);
        List<FillRecord> openFills = fillStore.currentCycleFills(rebalanceLedgerSymbol(settings.symbol()));
        RebalanceCycleContinuation context = fillStore.latestContinuation(rebalanceLedgerSymbol(settings.symbol()));
        if (context != null && (openFills.isEmpty() || !context.cycleStartedAt().equals(openFills.get(0).time()))) context = null;
        if (context != null && context.baseGridQty() == null) {
            FillRecord end = fillStore.cycleEndRecord(context.endExecutionId());
            BigDecimal qty = continuationBaseGridQty(openFills.get(0), end);
            context = new RebalanceCycleContinuation(context.endExecutionId(), context.symbol(), context.cycleStartedAt(),
                    context.pausedAt(), context.resumedAt(), context.referencePrice(), context.targetRatio(),
                    context.lowPrice(), context.highPrice(), context.targetRearmed(), context.ready(), qty);
        }
        service.ignoreHistoricalExecutions(fillStore.excludedCycleExecutions(rebalanceLedgerSymbol(settings.symbol())));
        service.configureContinuation(context, value -> {
            if (value.ready()) fillStore.markContinuationReady(value.endExecutionId());
            if (value.targetRearmed()) fillStore.rearmContinuationTarget(value.endExecutionId());
        });

        service.configureProfitExit(
                new RebalanceExitExchange(clientFactory, settings.symbol()),
                price -> fillStore.currentCycle(rebalanceLedgerSymbol(settings.symbol()), Instant.now(), price),
                this::recordRebalanceFill
        );
        return service;
    }

    private GridOrderPlanner rebalanceGridOrderPlanner(RebalanceSettings settings) {
        if (settings.category() == ProductCategory.LINEAR) {
            return new GridOrderPlanner(new ClientOrderIdFactory("RBAL"), BigDecimal.ONE,
                    (market, ledger, orderPrice, orderQty) -> false,
                    (market, ledger, orderPrice, orderQty) -> false,
                    symbol -> com.btcgrid.strategy.model.ProfitSizingState.empty(),
                    symbol -> fillStore.quantityRoundingState(rebalanceLedgerSymbol(symbol)));
        }
        return new GridOrderPlanner(
                new ClientOrderIdFactory("RBAL"),
                new BigDecimal(baseProperties.rawProperties()
                        .getProperty("grid.profitable-reduce-side-multiplier", "1.10")
                        .trim()),
                (market, ledger, orderPrice, orderQty) -> GridApplication.afterEstimatedOrderFee(
                        rebalanceCycleMarketPnl(settings.symbol(), market, orderPrice),
                        orderPrice,
                        orderQty,
                        profitSizingEstimatedFeeRate()
                ).signum() > 0,
                (market, ledger, orderPrice, orderQty) -> rebalanceCycleLossRateAfterEstimatedFee(
                        settings.symbol(),
                        market,
                        orderPrice,
                        orderQty
                ).compareTo(rebalanceLossAddTriggerRate().negate()) < 0,
                symbol -> fillStore.profitSizingState(rebalanceLedgerSymbol(symbol))
                        .withPermanentReduceTarget(rebalancePermanentReduceTarget(settings.symbol())),
                symbol -> fillStore.quantityRoundingState(rebalanceLedgerSymbol(symbol))
        );
    }

    private BigDecimal rebalanceCycleMarketPnl(
            String symbol,
            com.btcgrid.common.model.MarketSnapshot marketSnapshot,
            BigDecimal price
    ) {
        if (marketSnapshot == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal pnlPrice = price == null || price.signum() <= 0 ? marketSnapshot.markPrice() : price;
        CurrentCycleSummary cycle = fillStore.currentCycle(
                rebalanceLedgerSymbol(symbol),
                Instant.now(),
                pnlPrice
        );
        return cycle == null || cycle.markPricePnl() == null ? BigDecimal.ZERO : cycle.markPricePnl();
    }

    private BigDecimal rebalanceCycleLossRateAfterEstimatedFee(
            String symbol,
            com.btcgrid.common.model.MarketSnapshot marketSnapshot,
            BigDecimal price,
            BigDecimal orderQty
    ) {
        if (marketSnapshot == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal pnlPrice = price == null || price.signum() <= 0 ? marketSnapshot.markPrice() : price;
        CurrentCycleSummary cycle = fillStore.currentCycle(
                rebalanceLedgerSymbol(symbol),
                Instant.now(),
                pnlPrice
        );
        if (cycle == null || cycle.markPricePnl() == null
                || cycle.cumulativeValue() == null || cycle.cumulativeValue().signum() == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal pnlAfterFee = GridApplication.afterEstimatedOrderFee(
                cycle.markPricePnl(),
                pnlPrice,
                orderQty,
                profitSizingEstimatedFeeRate()
        );
        return pnlAfterFee.divide(cycle.cumulativeValue().abs(), 8, RoundingMode.HALF_UP);
    }

    private BigDecimal rebalanceLossAddTriggerRate() {
        return new BigDecimal(baseProperties.rawProperties()
                .getProperty("rebalance.loss-add-trigger-rate", "0.01")
                .trim()).max(BigDecimal.ZERO);
    }

    private BigDecimal gridLossAddTriggerRate() {
        return new BigDecimal(baseProperties.rawProperties()
                .getProperty("grid.loss-add-trigger-rate", "0.01")
                .trim()).max(BigDecimal.ZERO);
    }

    private BigDecimal rebalancePermanentReduceTarget(String symbol) {
        BigDecimal target = new BigDecimal(baseProperties.rawProperties()
                .getProperty("rebalance.permanent-profit-reduce-target-qty", "0")
                .trim()).max(BigDecimal.ZERO);
        if (target.signum() == 0) {
            return BigDecimal.ZERO;
        }
        long configuredStartMillis;
        try {
            configuredStartMillis = Long.parseLong(baseProperties.rawProperties()
                    .getProperty("rebalance.permanent-profit-reduce-cycle-start-millis", "0")
                    .trim());
        } catch (RuntimeException e) {
            return BigDecimal.ZERO;
        }
        CurrentCycleSummary cycle = fillStore.currentCycle(
                rebalanceLedgerSymbol(symbol),
                Instant.now(),
                BigDecimal.ZERO
        );
        if (cycle == null || cycle.startedAt() == null
                || cycle.startedAt().toEpochMilli() != configuredStartMillis) {
            return BigDecimal.ZERO;
        }
        return target;
    }

    private BigDecimal profitSizingEstimatedFeeRate() {
        return new BigDecimal(baseProperties.rawProperties()
                .getProperty("grid.profit-sizing-estimated-fee-rate", "0.0002")
                .trim());
    }

    private List<RebalanceBand> parseRebalanceBands(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<RebalanceBand> bands = new ArrayList<>();
        for (String token : value.split(",")) {
            String[] parts = token.trim().split(":");
            if (parts.length == 2) {
                bands.add(new RebalanceBand(new BigDecimal(parts[0].trim()), new BigDecimal(parts[1].trim())));
            }
        }
        return List.copyOf(bands);
    }

    public synchronized Map<String, Object> saveRebalanceConfig(RebalanceConfigRequest request) {
        RebalanceConfigRequest normalized = (request == null
                ? RebalanceConfigRequest.from(baseProperties.rebalanceSettings())
                : request).normalized();
        RebalanceConfigRequest existing = currentRebalanceConfig();
        RebalanceState runningState = currentRebalanceState();
        RebalanceMode existingMode = RebalanceMode.fromConfig(existing.mode());
        RebalanceMode normalizedMode = RebalanceMode.fromConfig(normalized.mode());
        boolean safeLongToShortHandoff = existingMode == RebalanceMode.AUTO_CYCLE
                && normalizedMode == RebalanceMode.AUTO_SHORT_CYCLE
                && runningState.activeSide() == TradeSide.BUY;
        if (!existingMode.equals(normalizedMode)
                && isActiveRebalanceCycleStatus(runningState.status())
                && !safeLongToShortHandoff) {
            return Map.of(
                    "ok", false,
                    "message", "当前再平衡 Cycle 正在运行，请等待本轮结束后再切换模式"
            );
        }
        try {
            Properties properties = new Properties();
            properties.setProperty("rebalance.enabled", String.valueOf(normalized.enabled()));
            properties.setProperty("rebalance.mode", normalized.mode());
            properties.setProperty("rebalance.auto-min-total-btc", normalized.autoMinTotalBtc());
            properties.setProperty("rebalance.auto-base-grid-qty", normalized.autoBaseGridQty());
            properties.setProperty("rebalance.auto-initial-steps", normalized.autoInitialSteps());
            properties.setProperty("rebalance.category", normalized.category());
            properties.setProperty("rebalance.symbol", normalized.symbol());
            properties.setProperty("rebalance.account-type", normalized.accountType());
            properties.setProperty("rebalance.base-coin", normalized.baseCoin());
            properties.setProperty("rebalance.quote-coin", normalized.quoteCoin());
            properties.setProperty("rebalance.price-targets", normalized.priceTargets());
            properties.setProperty("rebalance.ratio-threshold", normalized.ratioThreshold());
            properties.setProperty("rebalance.base-grid-spacing", normalized.baseGridSpacing());
            properties.setProperty("rebalance.grid-requote-shrink-factor", normalized.gridRequoteShrinkFactor());
            properties.setProperty("rebalance.base-grid-qty", normalized.baseGridQty());
            properties.setProperty("rebalance.max-initial-steps", normalized.maxInitialSteps());
            properties.setProperty("rebalance.max-order-qty", normalized.maxOrderQty());
            properties.setProperty("rebalance.max-inventory-qty", normalized.maxInventoryQty());
            properties.setProperty("rebalance.price-offset-ratio", normalized.priceOffsetRatio());
            properties.setProperty("rebalance.band-hysteresis-ratio", normalized.bandHysteresisRatio());
            properties.setProperty("rebalance.order-ttl-minutes", normalized.orderTtlMinutes());
            properties.setProperty("rebalance.confirmation-samples", normalized.confirmationSamples());
            properties.setProperty(
                    "rebalance.loss-add-trigger-rate",
                    baseProperties.rawProperties().getProperty("rebalance.loss-add-trigger-rate", "0.01")
            );
            properties.setProperty(
                    "rebalance.permanent-profit-reduce-target-qty",
                    baseProperties.rawProperties().getProperty(
                            "rebalance.permanent-profit-reduce-target-qty",
                            "0"
                    )
            );
            properties.setProperty(
                    "rebalance.permanent-profit-reduce-cycle-start-millis",
                    baseProperties.rawProperties().getProperty(
                            "rebalance.permanent-profit-reduce-cycle-start-millis",
                            "0"
                    )
            );
            Path path = PathResolver.absolutePath(baseProperties.rebalanceSettings().configFilePath());
            Files.createDirectories(path.getParent());
            try (java.io.OutputStream outputStream = Files.newOutputStream(path)) {
                properties.store(outputStream, "btc_grid runtime rebalance config");
            }
            return Map.of(
                    "ok", true,
                    "config", normalized,
                    "path", path.toString(),
                    "message", applyRebalanceRuntime(normalized)
            );
        } catch (RuntimeException | java.io.IOException e) {
            return Map.of("ok", false, "message", e.getMessage() == null ? "保存失败" : e.getMessage());
        }
    }

    private boolean isActiveRebalanceCycleStatus(String status) {
        return "GRID_OPENING".equals(status) || "GRID_ACTIVE".equals(status);
    }

    public synchronized Map<String, Object> startRebalance() {
        RebalanceSettings settings = currentRebalanceSettings();
        if (!settings.enabled()) {
            return Map.of("ok", false, "message", "请先勾选并保存启用再平衡");
        }
        boolean wasStopped = rebalanceStoppedByUser();
        try {
            if (wasStopped) reconcileStoppedRebalance(settings);
            startRebalanceRunner(settings);
            if (activeRebalanceRunner == null || !activeRebalanceRunner.isRunning())
                return Map.of("ok", false, "message", "再平衡恢复核对未通过，监控保持停止");
            boolean resumed = activeRebalanceRunner.resumeAfterManualCycleExit();
            return Map.of("ok", true, "message", resumed ? "手动平仓暂停已解除，再平衡监控已启动" : "再平衡监控已启动");
        } catch (RuntimeException e) {
            if (wasStopped) markRebalanceStoppedByUser("恢复核对未通过，保持手动停止");
            return Map.of("ok", false, "message", String.valueOf(e.getMessage()));
        }
    }

    public synchronized Map<String, Object> stopRebalance() {
        RebalanceLiveRunner runner = activeRebalanceRunner;
        if (runner != null) runner.suspendOrderPlacement();
        markRebalanceStoppedByUser("监控已停止，正在撤单并核对成交");
        try {
            stopRebalanceRunner();
            reconcileStoppedRebalance(currentRebalanceSettings());
            markRebalanceStoppedByUser("监控已停止，交易所再平衡挂单已清空");
            return Map.of("ok", true, "message", "再平衡已停止，交易所挂单已清空，保留当前 Cycle");
        } catch (RuntimeException e) {
            String message = "再平衡已停止，撤单或成交待核对：" + e.getMessage();
            markRebalanceStoppedByUser(message);
            eventLogger.warn("rebalance.stop.reconciliation.pending", Map.of("message", message));
            return Map.of("ok", false, "message", message);
        }
    }

    private Map<String, Object> cancelRebalanceOrder(String clientOrderId, String requestedSymbol) {
        RebalanceSettings settings = currentRebalanceSettings();
        if (requestedSymbol != null && !requestedSymbol.isBlank() && !settings.symbol().equalsIgnoreCase(requestedSymbol))
            return Map.of("ok", false, "message", "委托标的不属于当前再平衡策略");
        try {
            BybitSdkOrderQueryGateway query = new BybitSdkOrderQueryGateway(clientFactory, settings.category());
            Optional<WorkingOrder> open = query.fetchOpenOrders(settings.symbol()).stream()
                    .filter(order -> clientOrderId.equals(order.clientOrderId())).findFirst();
            if (open.isEmpty()) {
                query.fetchRecentOrders(settings.symbol(), Set.of(clientOrderId)).forEach(rebalanceWorkingOrderRegistry::trackRemote);
                return Map.of("ok", true, "message", "交易所该委托已无活动挂单");
            }
            rebalanceWorkingOrderRegistry.trackRemote(open.get());
            new BybitSdkTradeGateway(clientFactory, settings.category()).cancel(settings.symbol(), clientOrderId);
            rebalanceWorkingOrderRegistry.markCancelPending(clientOrderId, Instant.now());
            return Map.of("ok", true, "message", "再平衡撤单已提交，等待交易所终态");
        } catch (RuntimeException e) {
            return Map.of("ok", false, "message", String.valueOf(e.getMessage()));
        }
    }

    private void reconcileStoppedRebalance(RebalanceSettings settings) {
        String symbol = settings.symbol();
        String ledgerSymbol = rebalanceLedgerSymbol(symbol);
        List<FillRecord> current = fillStore.currentCycleFills(ledgerSymbol);
        RebalanceCycleContinuation resumed = fillStore.latestContinuation(ledgerSymbol);
        Instant start = current.stream().filter(f -> "BUY".equals(f.side()) || "SELL".equals(f.side()))
                .map(FillRecord::time).max(Instant::compareTo).orElseGet(() -> currentRebalanceState().updatedAt());
        if (resumed != null && !current.isEmpty() && resumed.cycleStartedAt().equals(current.get(0).time())
                && resumed.resumedAt().isAfter(start)) start = resumed.resumedAt();
        Set<String> excluded = fillStore.excludedCycleExecutions(ledgerSymbol);
        Set<String> recorded = new LinkedHashSet<>(excluded);
        current.forEach(fill -> recorded.add(fill.executionId()));
        RebalanceStopOrders.reconcile(symbol, start, rebalanceWorkingOrderRegistry,
                new BybitSdkOrderQueryGateway(clientFactory, settings.category()),
                new BybitSdkTradeGateway(clientFactory, settings.category()),
                fill -> { if (recorded.add(fill.executionId())) recordRebalanceFill(fill, true); });
    }

    private FillRecord eligibleCycleEnd(String executionId) {
        String symbol = rebalanceLedgerSymbol(currentRebalanceSettings().symbol());
        FillRecord end = fillStore.cycleEndRecord(executionId);
        if (end == null || !symbol.equals(end.symbol()) || fillStore.continuationUsed(end.executionId()))
            throw new IllegalStateException("所选 Cycle 不存在或已经续跑，请刷新历史记录");
        Object reason = metadataValue(end,"endReason");
        if (!("target ratio reached; rebalance grid stopped".equals(reason)
                || "目标资产比例达到，撤单完成，Cycle 结束并保留仓位".equals(reason))
                || end.cumulativeQty() == null || end.cumulativeQty().signum() == 0)
            throw new IllegalStateException("仅支持因目标比例达到而结束、且仍保留仓位的 Cycle");
        return end;
    }

    private FillRecord continuableCycleEnd(String executionId) {
        FillRecord end=eligibleCycleEnd(executionId);
        if(!fillStore.currentCycleFills(end.symbol()).isEmpty())throw new IllegalStateException("已有正在运行的 Cycle，无法接回其他历史 Cycle");
        return end;
    }

    private RebalancePriceRangeStore.Range continuationRange(FillRecord end) throws IOException {
        Object saved = metadataValue(end,"continuationRange");
        if (saved != null) return OBJECT_MAPPER.convertValue(saved,RebalancePriceRangeStore.Range.class);
        // Legacy ends did not capture a price range. Require an explicitly saved
        // range and disclose that fallback in the confirmation; never invent one.
        Path path = continuationRangePath();
        if (!Files.isRegularFile(path)) throw new IllegalStateException("缺少已保存的波段价格区间，请先保存高低价");
        return new RebalancePriceRangeStore(path).load();
    }

    private BigDecimal continuationBaseGridQty(FillRecord first, FillRecord end) {
        BigDecimal saved = RebalanceService.savedCycleGridQty(end);
        if (saved == null) saved = RebalanceService.savedCycleGridQty(first);
        if (saved != null) return saved;
        // Older monitor Cycles saved the global defaults at the end. Recover the quantity
        // from the start event for this exact Cycle instead of applying today's defaults.
        Object startRatio = metadataValue(first, "startRatio");
        if (startRatio != null) {
            Path log = PathResolver.absolutePath(baseProperties.runtimeSettings().logFilePath());
            long firstMillis = first.time().toEpochMilli();
            BigDecimal ratio = new BigDecimal(startRatio.toString());
            for (Path candidate : List.of(log, Path.of(log + ".1"))) {
                if (!Files.isRegularFile(candidate)) continue;
                try (var lines = Files.lines(candidate)) {
                    Optional<BigDecimal> qty = lines.filter(line -> line.contains("rebalance.grid.start"))
                            .map(line -> gridQtyFromStartEvent(line, first, firstMillis, ratio))
                            .filter(java.util.Objects::nonNull).findFirst();
                    if (qty.isPresent()) return qty.get();
                } catch (IOException e) {
                    eventLogger.warn("rebalance.continuation.start-log.unavailable", Map.of("path", candidate.toString()));
                }
            }
        }
        throw new IllegalStateException("原 Cycle 缺少可核验的基础单格数量，无法恢复委托");
    }

    private BigDecimal gridQtyFromStartEvent(String line, FillRecord first, long firstMillis, BigDecimal startRatio) {
        try {
            var event = OBJECT_MAPPER.readTree(line);
            var payload = event.path("payload");
            var qty = payload.path("baseGridQty");
            if (Math.abs(event.path("ts").decimalValue().movePointRight(3).longValue() - firstMillis) <= 10_000
                    && displaySymbol(first.symbol()).equals(payload.path("symbol").asText())
                    && first.side().equals(payload.path("side").asText())
                    && payload.path("currentRatio").decimalValue().compareTo(startRatio) == 0
                    && qty.isNumber() && qty.decimalValue().signum() > 0) {
                return qty.decimalValue();
            }
        } catch (IOException ignored) {
            // Continue past malformed legacy log lines.
        }
        return null;
    }

    private Path continuationRangePath() {
        String configured = System.getProperty("btcgrid.priceRangeConfigFile", "");
        return configured.isBlank()
                ? PathResolver.absolutePath(currentRebalanceSettings().configFilePath()).getParent().resolve("rebalance-price-range.properties")
                : PathResolver.absolutePath(configured);
    }

    private com.fasterxml.jackson.databind.JsonNode continuationSettings() {
        com.fasterxml.jackson.databind.node.ObjectNode value = OBJECT_MAPPER.valueToTree(currentRebalanceConfig());
        value.remove(List.of("enabled","configFilePath","stateFilePath"));
        return value;
    }

    private String continuationConfirmation(String executionId, RebalancePriceRangeStore.Range range, boolean customRange,
                                            BigDecimal baseGridQty) {
        try {
            String material=executionId+"|"+range.lowPrice().stripTrailingZeros().toPlainString()+"|"
                    +range.highPrice().stripTrailingZeros().toPlainString()+"|"+continuationSettings()+"|"+fillStore.continuationRevision(rebalanceLedgerSymbol(currentRebalanceSettings().symbol()));
            if (customRange) material += "|custom-range";
            material += "|" + baseGridQty.stripTrailingZeros().toPlainString();
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public synchronized Map<String,Object> previewRebalanceContinuation(String executionId) {
        return previewRebalanceContinuation(executionId, "", "");
    }

    public synchronized Map<String,Object> previewRebalanceContinuation(String executionId, String lowPrice, String highPrice) {
        try {
            FillRecord end = continuableCycleEnd(executionId);
            boolean customRange = !lowPrice.isBlank() || !highPrice.isBlank();
            RebalancePriceRangeStore.Range range = customRange
                    ? customContinuationRange(lowPrice, highPrice) : continuationRange(end);
            Object savedSettings = metadataValue(end,"continuationSettings");
            if (savedSettings != null && !OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(savedSettings)).equals(OBJECT_MAPPER.readTree(continuationSettings().toString())))
                throw new IllegalStateException("网格参数与结束时快照不同，请先恢复原参数");
            RebalanceState state = currentRebalanceState();
            if (activeRebalanceRunner == null || !activeRebalanceRunner.isRunning())
                throw new IllegalStateException("请先启动再平衡监控，续跑操作不会另开初始仓位");
            activeRebalanceRunner.assertContinuationReady();
            if (state.lastPrice() == null || state.updatedAt() == null
                    || state.updatedAt().isBefore(Instant.now().minusSeconds(30)))
                throw new IllegalStateException("当前行情尚未就绪，请等待新快照");
            List<FillRecord> selected=fillStore.cycleFills(executionId);
            if(selected.isEmpty())throw new IllegalStateException("原 Cycle 成交不完整");
            BigDecimal baseGridQty = continuationBaseGridQty(selected.get(0), end);
            Map<String,Object> quote=activeRebalanceRunner.previewEndedCycle(selected, end, baseGridQty);
            BigDecimal currentPrice=(BigDecimal)quote.get("currentPrice");
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("endTime",end.time());result.put("startedAt",selected.get(0).time());
            result.put("retainedQty",end.cumulativeQty());result.put("orders",quote.get("orders"));
            result.put("ok",true); result.put("executionId",end.executionId());
            result.put("referencePrice",end.price()); result.put("currentPrice",currentPrice);
            result.put("priceDifference",currentPrice.subtract(end.price()));
            result.put("baseGridQty", baseGridQty);
            result.put("confirmation",continuationConfirmation(executionId,range,customRange,baseGridQty));
            result.put("range",range); result.put("canContinue",range.lowPrice().compareTo(currentPrice)<=0
                    && range.highPrice().compareTo(currentPrice)>=0);
            result.put("message",Boolean.TRUE.equals(result.get("canContinue"))
                    ? "将以结束价为参考，按当前价差恢复挂单；原成交、费用、盈亏继续累计"
                    : "当前价格不在续跑区间内，未恢复、未下单");
            result.put("rangeSource", customRange ? "用户为本次续跑指定的区间"
                    : metadataValue(end,"continuationRange")==null
                    ? "旧记录未保存区间，使用当前已保存波段区间" : "Cycle 结束时保存的区间");
            result.put("settingsSource",savedSettings==null
                    ? "旧记录未保存参数，使用当前已保存网格参数" : "与 Cycle 结束时的网格参数一致");
            return result;
        } catch (RuntimeException | IOException e) {
            return Map.of("ok",false,"canContinue",false,"message",String.valueOf(e.getMessage()));
        }
    }

    private RebalancePriceRangeStore.Range customContinuationRange(String lowPrice, String highPrice) {
        try {
            return new RebalancePriceRangeStore.Range(new BigDecimal(lowPrice.trim()), new BigDecimal(highPrice.trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("请填写有效的续跑最低价和最高价");
        }
    }

    public synchronized Map<String,Object> continueRebalanceCycle(String executionId,String confirmation) {
        return continueRebalanceCycle(executionId, confirmation, "", "");
    }

    public synchronized Map<String,Object> continueRebalanceCycle(String executionId, String confirmation,
                                                                  String lowPrice, String highPrice) {
        Map<String,Object> preview = previewRebalanceContinuation(executionId, lowPrice, highPrice);
        if (!Boolean.TRUE.equals(preview.get("ok"))) return preview;
        if (!Boolean.TRUE.equals(preview.get("canContinue"))) {
            Map<String,Object> rejected = new LinkedHashMap<>(preview); rejected.put("ok",false); return rejected;
        }
        if (confirmation == null || !confirmation.equals(preview.get("confirmation")))
            return Map.of("ok",false,"message","续跑区间或网格参数已变化，请重新预览并确认");
        try {
            FillRecord end = continuableCycleEnd(executionId);
            List<FillRecord> fills = fillStore.cycleFills(executionId);
            if (fills.isEmpty()) throw new IllegalStateException("原 Cycle 成交记录不完整");
            RebalancePriceRangeStore.Range range = (RebalancePriceRangeStore.Range)preview.get("range");
            Object target = metadataValue(end,"targetRatio");
            if (target == null) throw new IllegalStateException("缺少原 Cycle 目标比例");
            RebalanceCycleContinuation context = new RebalanceCycleContinuation(executionId,end.symbol(),
                    fills.get(0).time(),end.time(),Instant.now(),end.price(),new BigDecimal(target.toString()),
                    range.lowPrice(),range.highPrice(),false,false,(BigDecimal) preview.get("baseGridQty"));
            activeRebalanceRunner.continueEndedCycle(fills,end,context,() -> {
                fillStore.continueCycle(context);
                activeRebalanceRunner.ignoreHistoricalExecutions(fillStore.excludedCycleExecutions(end.symbol()));
            });
            return Map.of("ok",true,"message","已接回原 Cycle；以结束价为参考恢复网格，成交以交易所回报为准",
                    "executionId",executionId,"referencePrice",end.price());
        } catch (RuntimeException e) {
            return Map.of("ok",false,"message",String.valueOf(e.getMessage()));
        }
    }

    public synchronized Map<String, Object> closeRebalanceCycle() {
        if (activeRebalanceRunner == null || !activeRebalanceRunner.isRunning())
            return Map.of("ok", false, "message", "再平衡监控未运行，无法平仓当前 Cycle");
        try {
            activeRebalanceRunner.requestManualCycleExit();
            return Map.of("ok", true, "message", "已锁定当前 Cycle；正在撤单，核对成交后按盘口最近价限价平仓");
        } catch (IllegalStateException e) {
            return Map.of("ok", false, "message", e.getMessage());
        }
    }

    public synchronized Map<String, Object> reduceRebalanceCycle() {
        if (activeRebalanceRunner == null || !activeRebalanceRunner.isRunning())
            return Map.of("ok", false, "message", "再平衡监控未运行，无法减仓当前 Cycle");
        try {
            BigDecimal qty = activeRebalanceRunner.requestManualReduction();
            return Map.of("ok", true, "message", "已锁定手动减仓 " + qty.toPlainString()
                    + " BTC；撤单并核对成交后按盘口限价下单，成交后继续当前 Cycle");
        } catch (IllegalStateException e) {
            return Map.of("ok", false, "message", e.getMessage());
        }
    }

    public synchronized Map<String, Object> addRebalanceCycle() {
        if (activeRebalanceRunner == null || !activeRebalanceRunner.isRunning())
            return Map.of("ok", false, "message", "再平衡监控未运行，无法加仓当前 Cycle");
        try {
            BigDecimal qty = activeRebalanceRunner.requestManualAddition();
            return Map.of("ok", true, "message", "已锁定手动加仓 " + qty.toPlainString()
                    + " BTC；撤单并核对成交后按当前持仓方向限价下单，成交后继续按原动态水位规则管理当前 Cycle");
        } catch (IllegalStateException e) {
            return Map.of("ok", false, "message", e.getMessage());
        }
    }

    private boolean rebalanceStoppedByUser() {
        return "STOPPED_BY_USER".equals(currentRebalanceState().status());
    }

    private void markRebalanceStoppedByUser(String message) {
        RebalanceSettings settings = currentRebalanceSettings();
        FileRebalanceStateStore stateStore = new FileRebalanceStateStore(PathResolver.absolutePath(settings.stateFilePath()));
        RebalanceState previous = stateStore.load().orElse(RebalanceState.initial(settings.enabled(), settings.symbol()));
        String symbol = rebalanceLedgerSymbol(settings.symbol());
        List<FillRecord> current = fillStore.currentCycleFills(symbol);
        RebalanceCycleContinuation resumed = fillStore.latestContinuation(symbol);
        BigDecimal targetRatio = resumed != null && !current.isEmpty() && resumed.cycleStartedAt().equals(current.get(0).time())
                ? resumed.targetRatio() : previous.targetRatio();
        stateStore.save(new RebalanceState(
                settings.enabled(),
                settings.symbol(),
                "STOPPED_BY_USER",
                targetRatio,
                previous.currentRatio(),
                previous.baseBalance(),
                previous.contractPositionQty(),
                previous.netBaseQty(),
                previous.totalEquityUsdt(),
                previous.lastPrice(),
                previous.activeSide(),
                null,
                previous.activeOrderCreatedAt(),
                null,
                previous.ratioSamples(),
                "STOPPED_BY_USER".equals(previous.status()) ? previous.updatedAt() : Instant.now(),
                message
        ));
    }

    private String applyRebalanceRuntime(RebalanceConfigRequest config) {
        if (rebalanceStoppedByUser()) return "再平衡配置已保存，保持手动停止";
        if (config.enabled()) {
            stopRebalanceRunner();
            startRebalanceRunner(currentRebalanceSettings());
            return "再平衡配置已保存，监控已启动";
        }
        stopRebalanceRunner();
        return "再平衡配置已保存，监控已停止";
    }

    private void startRebalanceRunner(RebalanceSettings settings) {
        if (activeRebalanceRunner != null && activeRebalanceRunner.isRunning()) {
            return;
        }
        if (baseProperties.bybitSdkConfig().apiKey().isBlank() || baseProperties.bybitSdkConfig().apiSecret().isBlank()) {
            eventLogger.warn("rebalance.live.start.skipped", Map.of("reason", "missing bybit api key or secret"));
            return;
        }
        recoverRebalanceOpenOrders(settings);
        RebalanceService rebalanceService = buildRebalanceService(settings, rebalanceWorkingOrderRegistry);
        List<WorkingOrder> activeOpenOrders = rebalanceOrders().stream()
                .filter(order -> order.status() == OrderStatus.NEW)
                .toList();
        RebalanceState persistedState = new FileRebalanceStateStore(PathResolver.absolutePath(settings.stateFilePath()))
                .load()
                .orElseGet(() -> RebalanceState.initial(settings.enabled(), settings.symbol()));
        List<FillRecord> currentCycleFills = latestRebalanceCycleFills(settings.symbol());
        boolean openCycleInLedger = !currentCycleFills.isEmpty()
                && currentCycleFills.get(currentCycleFills.size() - 1).cumulativeQty() != null
                && currentCycleFills.get(currentCycleFills.size() - 1).cumulativeQty().signum() != 0;
        boolean recoveryExpected = isActiveRebalanceCycleStatus(persistedState.status())
                || !activeOpenOrders.isEmpty()
                || openCycleInLedger;
        if (recoveryExpected && currentCycleFills.isEmpty()) {
            eventLogger.error("rebalance.recovery.blocked", Map.of(
                    "symbol", settings.symbol(),
                    "persistedStatus", persistedState.status(),
                    "openOrders", activeOpenOrders.size(),
                    "reason", "active cycle evidence exists but no complete cycle fills were recovered"
            ));
            alertService.warning(
                    "REBALANCE_RECOVERY_BLOCKED",
                    "Rebalance recovery blocked to prevent a duplicate initial order",
                    Map.of(
                            "symbol", settings.symbol(),
                            "persistedStatus", persistedState.status(),
                            "openOrders", activeOpenOrders.size()
                    )
            );
            return;
        }
        if (recoveryExpected) {
            rebalanceService.restoreActiveCycle(
                    currentCycleFills,
                    activeOpenOrders
            );
        }
        RebalanceLiveRunner runner = new RebalanceLiveRunner(
                rebalanceService,
                new BybitSdkPrivateStreamGateway(baseProperties.bybitSdkConfig()),
                new BybitSdkOrderQueryGateway(clientFactory, settings.category()),
                new BybitSdkFundingFeeQueryGateway(clientFactory, settings.category()),
                rebalanceWorkingOrderRegistry,
                eventLogger,
                alertService,
                baseProperties.runtimeSettings().marketPollInterval(),
                this::recordRebalanceFill,
                this::recordRebalanceFundingFee
        );
        activeRebalanceRunner = runner;
        try {
            runner.start();
        } catch (RuntimeException e) {
            activeRebalanceRunner = null;
            try {
                runner.close();
            } catch (RuntimeException closeException) {
                e.addSuppressed(closeException);
            }
            eventLogger.error("rebalance.live.start.failed", Map.of("message", e.getMessage()));
            alertService.warning("REBALANCE_LIVE_START_FAILED", "Rebalance live start failed", Map.of("message", e.getMessage()));
            throw e;
        }
    }

    private void recoverRebalanceOpenOrders(RebalanceSettings settings) {
        try {
            List<WorkingOrder> openOrders = new BybitSdkOrderQueryGateway(clientFactory, settings.category())
                    .fetchOpenOrders(settings.symbol())
                    .stream()
                    .filter(order -> RebalanceService.isRebalanceClientOrder(order.clientOrderId()))
                    .toList();
            for (WorkingOrder order : openOrders) {
                rebalanceWorkingOrderRegistry.trackRemote(order);
            }
            if (!openOrders.isEmpty()) {
                eventLogger.info("rebalance.open-orders.recovered", Map.of(
                        "symbol", settings.symbol(),
                        "count", openOrders.size()
                ));
            }
        } catch (RuntimeException e) {
            eventLogger.warn("rebalance.open-orders.recover.failed", Map.of(
                    "symbol", settings.symbol(),
                    "message", e.getMessage()
            ));
        }
    }

    private void stopRebalanceRunner() {
        RebalanceLiveRunner runner = activeRebalanceRunner;
        activeRebalanceRunner = null;
        if (runner != null) {
            runner.close();
        }
    }

    private void runFlattenAndStop(GridLiveRunner runner, Instant startedAt) {
        try {
            eventLogger.info("flatten.stop.started", Map.of(
                    "symbol", runner.snapshot().symbol(),
                    "startedAt", startedAt.toString()
            ));
            runner.flattenAndStop();
            FlattenStopStatus completed = FlattenStopStatus.completed(startedAt, Instant.now(), "平仓并停止已完成");
            flattenStopStatus.set(completed);
            eventLogger.info("flatten.stop.completed", Map.of(
                    "symbol", runner.snapshot().symbol(),
                    "startedAt", startedAt.toString(),
                    "finishedAt", completed.finishedAt().toString()
            ));
        } catch (RuntimeException e) {
            // Keep the runner attached: pending exchange orders still need monitoring.
            FlattenStopStatus failed = FlattenStopStatus.pending(startedAt, Instant.now(), e.getMessage());
            flattenStopStatus.set(failed);
            eventLogger.error("flatten.stop.failed", Map.of(
                    "startedAt", startedAt.toString(),
                    "finishedAt", failed.finishedAt().toString(),
                    "message", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()
            ));
            alertService.warning("FLATTEN_STOP_FAILED", "Flatten and stop failed", Map.of(
                    "message", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()
            ));
        }
    }

    public synchronized Map<String, Object> reconcileFlattenCycle() {
        StrategyStateSnapshot saved = stateStore.load().orElse(null);
        if (saved == null || saved.safetyState() == null || !saved.safetyState().stopRequested()) {
            return Map.of("ok", false, "message", "缺少可信的清仓恢复状态，禁止按钱包余额补造策略成交，请人工核对");
        }
        if (activeRunner == null || !activeRunner.isRunning()) return resume();
        return Map.of("ok", true, "message", "已保留监控；原策略与清仓成交由同一恢复流程入账", "recoveryStatus", activeRunner.recoveryStatus());
    }

    public synchronized Map<String, Object> unlockFlattenStop() {
        StrategyStateSnapshot saved = stateStore.load().orElse(null);
        if (flattenStopLocked.get() && (saved == null || saved.safetyState() == null
                || !saved.safetyState().ledgerTrusted() || saved.safetyState().executionsThrough() == null)) {
            return Map.of("ok", false, "message", "停止任务的可信状态或账本证据缺失，禁止解除锁定，请人工核对");
        }
        if (saved != null && saved.safetyState() != null && saved.safetyState().stopRequested()
                && (saved.ledgerSnapshot().netQty().signum() != 0 || saved.trackedWorkingOrders() != null
                && saved.trackedWorkingOrders().stream().anyMatch(o -> o.status() == OrderStatus.NEW))) {
            return Map.of("ok", false, "message", "停止仍待确认或仍有策略持仓，禁止解除锁定；请继续恢复对账");
        }
        GridLiveRunner runner = activeRunner;
        if (runner != null && runner.isRunning()) {
            return Map.of("ok", false, "message", "策略仍在运行，不能解除清仓停止锁");
        }
        try {
            if (saved != null && saved.safetyState() != null) {
                GridSafetyState old = saved.safetyState();
                stateStore.save(new StrategyStateSnapshot(saved.ledgerSnapshot(), saved.runtimeState(), saved.activeSpacing(),
                        saved.processedExecutionIds(), saved.trackedWorkingOrders(), saved.cycleConfig(),
                        new GridSafetyState(false, null, old.executionsThrough(), old.ledgerTrusted(), old.accountedExecutionQty())));
            }
            Files.deleteIfExists(flattenStopLockPath);
            flattenStopLocked.set(false);
            flattenStopStatus.set(FlattenStopStatus.idle());
            eventLogger.info("flatten.stop.unlocked", Map.of("lockFile", flattenStopLockPath.toString()));
            return Map.of("ok", true, "message", "清仓停止锁已解除");
        } catch (IOException e) {
            return Map.of("ok", false, "message", "解除清仓停止锁失败: " + e.getMessage());
        }
    }

    private void persistFlattenStopLock() {
        try {
            Path parent = flattenStopLockPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(flattenStopLockPath, Instant.now().toString());
            flattenStopLocked.set(true);
            eventLogger.info("flatten.stop.locked", Map.of("lockFile", flattenStopLockPath.toString()));
        } catch (IOException e) {
            throw new IllegalStateException("无法写入清仓停止锁: " + e.getMessage(), e);
        }
    }

    public List<FillRecord> recentFills() {
        return fillStore.currentCycleFills(snapshot().symbol());
    }

    public CurrentCycleFillPage fillsPage(int limit, int offset, String minPrice, String maxPrice) {
        return fillStore.currentCycleFillsPage(
                snapshot().symbol(),
                normalizePageLimit(limit),
                Math.max(0, offset),
                parsePriceFilter(minPrice),
                parsePriceFilter(maxPrice)
        );
    }

    public List<FillRecord> fundingFees() {
        return fillStore.currentCycleFills(snapshot().symbol()).stream()
                .filter(fill -> fill != null && "FUNDING_FEE".equals(fill.side()))
                .toList();
    }

    public List<FillRecord> recentCycles() {
        return fillStore.recentCycles(200);
    }

    public List<FillRecord> cycleFills(String cycleExecutionId) {
        return fillStore.cycleFills(cycleExecutionId);
    }

    public CycleFillPage cycleFillsPage(String cycleExecutionId, int limit, int offset) {
        return fillStore.cycleFillsPage(
                cycleExecutionId,
                normalizePageLimit(limit),
                Math.max(0, offset)
        );
    }

    private static int normalizePageLimit(int limit) {
        if (limit <= 0) {
            return 50;
        }
        return Math.min(500, Math.max(1, limit));
    }

    public Map<String, Object> cycleConfig(String cycleExecutionId) {
        Optional<FillRecord> cycleEnd = fillStore.recentCycles(1000).stream()
                .filter(record -> record.executionId() != null && record.executionId().equals(cycleExecutionId))
                .findFirst();
        if (cycleEnd.isEmpty()) {
            return Map.of("ok", false, "message", "cycle not found");
        }
        String configJson = cycleEnd.get().configJson();
        if (configJson != null && !configJson.isBlank()) {
            try {
                return Map.of(
                        "ok", true,
                        "exact", true,
                        "config", OBJECT_MAPPER.readValue(configJson, StartRequest.class)
                );
            } catch (JsonProcessingException e) {
                return Map.of(
                        "ok", false,
                        "message", "failed to read saved cycle config: " + e.getOriginalMessage()
                );
            }
        }
        StartRequest inferred = inferCycleConfig(cycleEnd.get(), fillStore.cycleFills(cycleExecutionId));
        return Map.of(
                "ok", true,
                "exact", false,
                "config", inferred,
                "message", "该历史 Cycle 没有保存完整参数，已从成交记录尽量回填；请检查后再启动"
        );
    }

    public CurrentCycleSummary currentCycle() {
        RuntimeStatusSnapshot snapshot = snapshot();
        BigDecimal markPrice = snapshot.latestMarketSnapshot() == null
                ? null
                : snapshot.latestMarketSnapshot().markPrice();
        return fillStore.currentCycle(snapshot.symbol(), Instant.now(), markPrice);
    }

    void recordFill(FillEvent fillEvent) {
        RuntimeStatusSnapshot runtimeSnapshot = currentRuntimeSnapshot();
        if (fillEvent.symbol() == null || !fillEvent.symbol().equalsIgnoreCase(runtimeSnapshot.symbol())) {
            return;
        }
        StrategyLedgerSnapshot ledgerSnapshot = runtimeSnapshot.ledgerSnapshot();
        boolean startsNewCycle = ClientOrderIds.isInitialPositionOrder(fillEvent.clientOrderId());
        List<FillRecord> currentCycleFills = startsNewCycle ? List.of() : fillStore.currentCycleFills(fillEvent.symbol());
        FillRecord previous = currentCycleFills.isEmpty() ? null : currentCycleFills.get(currentCycleFills.size() - 1);
        BigDecimal value = fillValue(fillEvent);
        BigDecimal fee = fillEvent.fee() == null ? BigDecimal.ZERO : fillEvent.fee();
        BigDecimal cumulativeQty = previous == null ? BigDecimal.ZERO : previous.cumulativeQty();
        BigDecimal cumulativeValue = previous == null ? BigDecimal.ZERO : previous.cumulativeValue();
        BigDecimal cumulativeFee = previous == null ? BigDecimal.ZERO : previous.cumulativeFee();
        BigDecimal netQtyDelta = fillEvent.netQtyDelta();
        if (fillEvent.side() == com.btcgrid.common.model.TradeSide.BUY) {
            cumulativeQty = cumulativeQty.add(netQtyDelta, MATH_CONTEXT);
            cumulativeValue = cumulativeValue.add(value, MATH_CONTEXT);
        } else {
            cumulativeQty = cumulativeQty.add(netQtyDelta, MATH_CONTEXT);
            cumulativeValue = cumulativeValue.subtract(value, MATH_CONTEXT);
        }
        cumulativeFee = cumulativeFee.add(fee, MATH_CONTEXT);
        BigDecimal markPrice = runtimeSnapshot.latestMarketSnapshot() == null
                ? fillEvent.fillPrice()
                : runtimeSnapshot.latestMarketSnapshot().markPrice();
        BigDecimal floatingPnlAtFill = cumulativeProfit(cumulativeQty, cumulativeValue, cumulativeFee, fillEvent.fillPrice());
        BigDecimal totalPnlAtFill = cumulativeProfit(cumulativeQty, cumulativeValue, cumulativeFee, markPrice);
        String fillMetadataJson = fillEvent.clientOrderId() != null
                && fillEvent.clientOrderId().startsWith("INVENTORY_RECONCILE_")
                ? inventoryReconciliationMetadataJson(currentCycleFills)
                : profitSizingMetadataJson(fillEvent, currentCycleFills, runtimeSnapshot);
        FillRecord record = new FillRecord(
                fillEvent.fillTime(),
                fillEvent.symbol(),
                fillEvent.side().name(),
                fillEvent.fillQty(),
                fillEvent.fillPrice(),
                value,
                fee,
                fillEvent.feeCurrency(),
                cumulativeQty,
                cumulativeValue,
                cumulativeFee,
                ledgerSnapshot.netQty(),
                ledgerSnapshot.avgEntryPrice(),
                ledgerSnapshot.realizedPnl(),
                floatingPnlAtFill,
                totalPnlAtFill,
                fillEvent.clientOrderId(),
                fillEvent.executionId(),
                fillMetadataJson
        );
        fillStore.save(record);
        if (shouldRecordCycleEndAfterFill(ledgerSnapshot.netQty())) {
            fillStore.save(cycleEndRecord(fillEvent, ledgerSnapshot, totalPnlAtFill, cumulativeQty, cumulativeValue, cumulativeFee));
        }
    }

    void recordFundingFee(FundingFeeEvent fundingFeeEvent) {
        RuntimeStatusSnapshot runtimeSnapshot = currentRuntimeSnapshot();
        if (fundingFeeEvent.symbol() == null || !fundingFeeEvent.symbol().equalsIgnoreCase(runtimeSnapshot.symbol())) {
            return;
        }
        StrategyLedgerSnapshot ledgerSnapshot = runtimeSnapshot.ledgerSnapshot();
        List<FillRecord> currentCycleFills = fillStore.currentCycleFills(fundingFeeEvent.symbol());
        FillRecord previous = currentCycleFills.isEmpty() ? null : currentCycleFills.get(currentCycleFills.size() - 1);
        BigDecimal cumulativeQty = previous == null ? ledgerSnapshot.netQty() : previous.cumulativeQty();
        BigDecimal cumulativeValue = previous == null ? BigDecimal.ZERO : previous.cumulativeValue();
        BigDecimal cumulativeFee = previous == null ? BigDecimal.ZERO : previous.cumulativeFee();
        BigDecimal fundingFee = fundingFeeEvent.fee() == null ? BigDecimal.ZERO : fundingFeeEvent.fee();
        cumulativeFee = cumulativeFee.subtract(fundingFee, MATH_CONTEXT);
        BigDecimal markPrice = runtimeSnapshot.latestMarketSnapshot() == null
                ? ledgerSnapshot.lastFillPrice()
                : runtimeSnapshot.latestMarketSnapshot().markPrice();
        BigDecimal fundingValue = ledgerSnapshot.netQty().abs().multiply(markPrice == null ? BigDecimal.ZERO : markPrice, MATH_CONTEXT);
        BigDecimal pnlAtFunding = cumulativeProfit(cumulativeQty, cumulativeValue, cumulativeFee, markPrice);
        String eventTime = String.valueOf(toEpochMillis(fundingFeeEvent.time()));
        fillStore.save(new FillRecord(
                fundingFeeEvent.time(),
                fundingFeeEvent.symbol(),
                "FUNDING_FEE",
                ledgerSnapshot.netQty().abs(),
                markPrice,
                fundingValue,
                fundingFee,
                fundingFeeEvent.feeCurrency(),
                cumulativeQty,
                cumulativeValue,
                cumulativeFee,
                ledgerSnapshot.netQty(),
                ledgerSnapshot.avgEntryPrice(),
                ledgerSnapshot.realizedPnl(),
                pnlAtFunding,
                pnlAtFunding,
                "FUNDING_FEE_" + fundingFeeEvent.symbol() + "_" + eventTime,
                fundingFeeEvent.executionId()
        ));
    }

    private void recordRebalanceFill(FillEvent fillEvent) {
        recordRebalanceFill(fillEvent, false);
    }

    private void recordRebalanceFill(FillEvent fillEvent, boolean stoppedRecovery) {
        synchronized (rebalanceFillLock) {
            recordRebalanceFillLocked(fillEvent, stoppedRecovery);
        }
    }

    private void recordRebalanceFillLocked(FillEvent fillEvent, boolean stoppedRecovery) {
        if (fillEvent == null || fillEvent.symbol() == null || !RebalanceService.isRebalanceClientOrder(fillEvent.clientOrderId())) {
            return;
        }
        String ledgerSymbol = rebalanceLedgerSymbol(fillEvent.symbol());
        List<FillRecord> currentCycleFills = fillStore.currentCycleFills(ledgerSymbol);
        FillRecord previous = currentCycleFills.isEmpty() ? null : currentCycleFills.get(currentCycleFills.size() - 1);
        BigDecimal value = fillValue(fillEvent);
        BigDecimal fee = fillEvent.fee() == null ? BigDecimal.ZERO : fillEvent.fee();
        BigDecimal cumulativeQty = previous == null ? BigDecimal.ZERO : previous.cumulativeQty();
        BigDecimal cumulativeValue = previous == null ? BigDecimal.ZERO : previous.cumulativeValue();
        BigDecimal cumulativeFee = previous == null ? BigDecimal.ZERO : previous.cumulativeFee();
        if (fillEvent.side() == com.btcgrid.common.model.TradeSide.BUY) {
            cumulativeQty = cumulativeQty.add(fillEvent.fillQty(), MATH_CONTEXT);
            cumulativeValue = cumulativeValue.add(value, MATH_CONTEXT);
        } else {
            cumulativeQty = cumulativeQty.subtract(fillEvent.fillQty(), MATH_CONTEXT);
            cumulativeValue = cumulativeValue.subtract(value, MATH_CONTEXT);
        }
        cumulativeFee = cumulativeFee.add(fee, MATH_CONTEXT);
        BigDecimal totalPnlAtFill = cumulativeProfit(cumulativeQty, cumulativeValue, cumulativeFee, fillEvent.fillPrice());
        String configJson = previous == null
                ? rebalanceStartMetadataJson()
                : rebalanceProfitSizingMetadataJson(fillEvent, currentCycleFills);
        if (RebalanceManualAdjustment.isManualOrder(fillEvent.clientOrderId())
                || (activeRebalanceRunner != null && activeRebalanceRunner.isManualAdjustmentOrder(fillEvent.clientOrderId()))) {
            configJson = RebalanceManualAdjustment.markMetadata(configJson);
        }
        if (stoppedRecovery) {
            try {
                var metadata = configJson == null ? OBJECT_MAPPER.createObjectNode()
                        : (com.fasterxml.jackson.databind.node.ObjectNode) OBJECT_MAPPER.readTree(configJson);
                configJson = metadata.put("stoppedRecovery", true).toString();
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("停止后补记成交的元数据无效", e);
            }
        }
        fillStore.save(new FillRecord(
                fillEvent.fillTime(),
                ledgerSymbol,
                fillEvent.side().name(),
                fillEvent.fillQty(),
                fillEvent.fillPrice(),
                value,
                fee,
                fillEvent.feeCurrency(),
                cumulativeQty,
                cumulativeValue,
                cumulativeFee,
                cumulativeQty,
                averagePrice(cumulativeQty, cumulativeValue),
                BigDecimal.ZERO,
                totalPnlAtFill,
                totalPnlAtFill,
                fillEvent.clientOrderId(),
                fillEvent.executionId(),
                configJson
        ));
    }

    private String rebalanceStartMetadataJson() {
        RebalanceState state = currentRebalanceState();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("startRatio", state.currentRatio());
        meta.put("targetRatio", state.targetRatio());
        BigDecimal baseGridQty = rebalanceMonitorStore.active().map(RebalanceMonitorRule::gridQty)
                .orElseGet(() -> activeRebalanceRunner == null ? null : activeRebalanceRunner.activeBaseGridQty());
        if (baseGridQty != null) meta.put("cycleBaseGridQty", baseGridQty);
        try {
            return OBJECT_MAPPER.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private void recordRebalanceFundingFee(FundingFeeEvent fundingFeeEvent) {
        if (fundingFeeEvent == null || fundingFeeEvent.symbol() == null) {
            return;
        }
        String ledgerSymbol = rebalanceLedgerSymbol(fundingFeeEvent.symbol());
        List<FillRecord> currentCycleFills = fillStore.currentCycleFills(ledgerSymbol);
        if (currentCycleFills.isEmpty()) {
            return;
        }
        FillRecord previous = currentCycleFills.get(currentCycleFills.size() - 1);
        BigDecimal fundingFee = fundingFeeEvent.fee() == null ? BigDecimal.ZERO : fundingFeeEvent.fee();
        BigDecimal cumulativeFee = previous.cumulativeFee().subtract(fundingFee, MATH_CONTEXT);
        BigDecimal price = previous.price();
        BigDecimal pnl = cumulativeProfit(previous.cumulativeQty(), previous.cumulativeValue(), cumulativeFee, price);
        String eventTime = String.valueOf(toEpochMillis(fundingFeeEvent.time()));
        fillStore.save(new FillRecord(
                fundingFeeEvent.time(),
                ledgerSymbol,
                "FUNDING_FEE",
                previous.cumulativeQty().abs(),
                price,
                previous.cumulativeQty().abs().multiply(price == null ? BigDecimal.ZERO : price, MATH_CONTEXT),
                fundingFee,
                fundingFeeEvent.feeCurrency(),
                previous.cumulativeQty(),
                previous.cumulativeValue(),
                cumulativeFee,
                previous.netQty(),
                previous.avgEntryPrice(),
                previous.realizedPnl(),
                pnl,
                pnl,
                "FUNDING_FEE_" + ledgerSymbol + "_" + eventTime,
                fundingFeeEvent.executionId()
        ));
    }

    private void recordRebalanceCycleEnd(String symbol, String reason) {
        String ledgerSymbol = rebalanceLedgerSymbol(symbol);
        List<FillRecord> fills = fillStore.currentCycleFills(ledgerSymbol);
        if (fills.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        FillRecord first = fills.get(0);
        FillRecord last = fills.get(fills.size() - 1);
        String executionId = "CYCLE_END_" + last.clientOrderId() + "_" + now.toEpochMilli();
        BigDecimal price = last.price() == null ? BigDecimal.ZERO : last.price();
        BigDecimal totalPnl = cumulativeProfit(last.cumulativeQty(), last.cumulativeValue(), last.cumulativeFee(), price);
        RebalanceState endingState = currentRebalanceState();
        String configJson = rebalanceCycleMetadataJson(fills, now, reason, endingState);
        fillStore.save(new FillRecord(
                now,
                ledgerSymbol,
                "CYCLE_END",
                BigDecimal.ZERO,
                price,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                "USDT",
                last.cumulativeQty(),
                last.cumulativeValue(),
                last.cumulativeFee(),
                last.netQty(),
                last.avgEntryPrice(),
                last.realizedPnl(),
                BigDecimal.ZERO,
                totalPnl,
                "CYCLE_END_" + last.clientOrderId(),
                executionId,
                configJson
        ));
        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("symbol", symbol);
        eventPayload.put("ledgerSymbol", ledgerSymbol);
        eventPayload.put("reason", reason == null ? "" : reason);
        eventPayload.put("executionId", executionId);
        eventPayload.put("totalPnl", totalPnl);
        eventPayload.put("startPrice", first.price());
        eventPayload.put("startRatio", metadataValue(first, "startRatio"));
        eventPayload.put("entryDirection", rebalanceEntryDirection(first));
        eventPayload.put("durationSeconds", Duration.between(first.time(), now).toSeconds());
        eventPayload.put("buyCount", countSide(fills, "BUY"));
        eventPayload.put("sellCount", countSide(fills, "SELL"));
        eventPayload.put("targetRatio", endingState.targetRatio());
        eventPayload.put("endRatio", endingState.currentRatio());
        eventLogger.info("rebalance.cycle.end", eventPayload);
    }

    private Map<String, Object> rebalanceCycleRow(FillRecord cycleEnd, String loggedReason) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("time", cycleEnd.time());
        row.put("symbol", cycleEnd.symbol());
        row.put("side", cycleEnd.side());
        row.put("qty", cycleEnd.qty());
        row.put("price", cycleEnd.price());
        row.put("totalPnlAtFill", cycleEnd.totalPnlAtFill());
        row.put("clientOrderId", cycleEnd.clientOrderId());
        row.put("executionId", cycleEnd.executionId());
        row.put("targetRatio", null);
        row.put("startRatio", null);
        row.put("startPrice", null);
        row.put("entryDirection", null);
        row.put("durationSeconds", null);
        row.put("buyCount", 0);
        row.put("sellCount", 0);
        row.put("fillCount", 0);
        row.put("endReason", loggedReason == null ? "" : loggedReason);
        row.put("endReasonLabel", endReasonLabel(loggedReason));
        if (cycleEnd.configJson() != null && !cycleEnd.configJson().isBlank()) {
            try {
                Map<String, Object> meta = OBJECT_MAPPER.readValue(cycleEnd.configJson(), Map.class);
                row.putAll(meta);
                Object reason = meta.get("endReason");
                if (reason != null && !String.valueOf(reason).isBlank()) {
                    row.put("endReasonLabel", endReasonLabel(String.valueOf(reason)));
                }
            } catch (Exception ignored) {
                // Fall back to derived fields below.
            }
        }
        List<FillRecord> fills = fillStore.cycleFills(cycleEnd.executionId());
        if (!fills.isEmpty()) {
            FillRecord first = fills.get(0);
            row.putIfAbsent("startPrice", first.price());
            if (row.get("startPrice") == null) {
                row.put("startPrice", first.price());
            }
            if (row.get("entryDirection") == null) {
                row.put("entryDirection", rebalanceEntryDirection(first));
            }
            if (row.get("durationSeconds") == null && first.time() != null && cycleEnd.time() != null) {
                row.put("durationSeconds", Duration.between(first.time(), cycleEnd.time()).toSeconds());
            }
            if (row.get("startRatio") == null) {
                row.put("startRatio", metadataValue(first, "startRatio"));
            }
            row.put("buyCount", countSide(fills, "BUY"));
            row.put("sellCount", countSide(fills, "SELL"));
            row.put("fillCount", tradingFillCount(fills));
            row.put("endReasonLabel", derivedEndReasonLabel(row, fills));
        }
        boolean canContinue = false;
        try { eligibleCycleEnd(cycleEnd.executionId()); canContinue = true; }
        catch (RuntimeException ignored) { }
        row.put("canContinue",canContinue);
        return row;
    }

    private Map<String, String> rebalanceCycleEndReasons() {
        Path path = PathResolver.absolutePath(baseProperties.runtimeSettings().logFilePath());
        if (!Files.exists(path)) {
            return Map.of();
        }
        Map<String, String> reasons = new HashMap<>();
        try (var lines = Files.lines(path)) {
            lines.forEach(line -> {
                try {
                    Map<String, Object> event = OBJECT_MAPPER.readValue(line, Map.class);
                    if (!"rebalance.cycle.end".equals(event.get("event"))) {
                        return;
                    }
                    Object payloadObject = event.get("payload");
                    if (!(payloadObject instanceof Map<?, ?> payload)) {
                        return;
                    }
                    Object executionId = payload.get("executionId");
                    Object reason = payload.get("reason");
                    if (executionId != null && reason != null) {
                        reasons.put(String.valueOf(executionId), String.valueOf(reason));
                    }
                } catch (Exception ignored) {
                    // Ignore unrelated or malformed log lines.
                }
            });
        } catch (Exception ignored) {
            return Map.of();
        }
        return reasons;
    }

    private String rebalanceCycleMetadataJson(List<FillRecord> fills, Instant endedAt, String reason, RebalanceState endingState) {
        FillRecord first = fills.get(0);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("startPrice", first.price());
        meta.put("startRatio", metadataValue(first, "startRatio"));
        meta.put("entryDirection", rebalanceEntryDirection(first));
        meta.put("durationSeconds", first.time() == null ? 0 : Duration.between(first.time(), endedAt).toSeconds());
        meta.put("endReason", reason == null ? "" : reason);
        meta.put("endReasonLabel", endReasonLabel(reason));
        meta.put("continuationSettings",continuationSettings());
        RebalanceCycleContinuation resumed = fillStore.latestContinuation(first.symbol());
        BigDecimal baseGridQty = resumed != null && resumed.cycleStartedAt().equals(first.time())
                ? resumed.baseGridQty() : RebalanceService.savedCycleGridQty(first);
        if (baseGridQty == null) baseGridQty = rebalanceMonitorStore.active().map(RebalanceMonitorRule::gridQty).orElse(null);
        if (baseGridQty != null) meta.put("cycleBaseGridQty", baseGridQty);
        try {
            Path rangePath = continuationRangePath();
            if (Files.isRegularFile(rangePath)) meta.put("continuationRange",new RebalancePriceRangeStore(rangePath).load());
        } catch (IOException e) {
            eventLogger.warn("rebalance.cycle.range-unavailable",Map.of("message",String.valueOf(e.getMessage())));
        }

        meta.put("targetRatio", endingState.targetRatio());
        meta.put("endRatio", endingState.currentRatio());
        meta.put("buyCount", countSide(fills, "BUY"));
        meta.put("sellCount", countSide(fills, "SELL"));
        meta.put("fillCount", tradingFillCount(fills));
        try {
            return OBJECT_MAPPER.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private Object metadataValue(FillRecord fill, String key) {
        if (fill == null || fill.configJson() == null || fill.configJson().isBlank()) {
            return null;
        }
        try {
            Map<String, Object> meta = OBJECT_MAPPER.readValue(fill.configJson(), Map.class);
            return meta.get(key);
        } catch (Exception ignored) {
            return null;
        }
    }

    private long countSide(List<FillRecord> fills, String side) {
        return fills.stream()
                .filter(fill -> fill != null && side.equals(fill.side()))
                .count();
    }

    private long tradingFillCount(List<FillRecord> fills) {
        return fills.stream()
                .filter(fill -> fill != null && ("BUY".equals(fill.side()) || "SELL".equals(fill.side())))
                .count();
    }

    private static String rebalanceEntryDirection(FillRecord first) {
        if (first == null) {
            return "";
        }
        if ("BUY".equals(first.side())) {
            return "LONG";
        }
        if ("SELL".equals(first.side())) {
            return "SHORT";
        }
        return "";
    }

    private static String endReasonLabel(String reason) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        if (reason.contains("target ratio reached")) {
            return "达到比例";
        }
        if (reason.contains("position crossed zero")) {
            return "穿过0";
        }
        if (reason.contains("position is flat")) {
            return "持仓为0";
        }
        return reason;
    }

    private static String derivedEndReasonLabel(Map<String, Object> row, List<FillRecord> fills) {
        String reason = string(row.get("endReason"));
        String fallback = endReasonLabel(reason);
        if (!reason.contains("position is flat") || fills == null || fills.isEmpty()) {
            return fallback;
        }
        FillRecord last = fills.get(fills.size() - 1);
        if (last == null || last.cumulativeQty() == null || last.cumulativeQty().signum() == 0) {
            return fallback;
        }
        String entryDirection = string(row.get("entryDirection"));
        if (("SHORT".equals(entryDirection) && last.cumulativeQty().signum() > 0)
                || ("LONG".equals(entryDirection) && last.cumulativeQty().signum() < 0)) {
            return "穿过0";
        }
        return fallback;
    }

    private List<FillRecord> latestRebalanceCycleFills(String symbol) {
        return fillStore.currentCycleFills(rebalanceLedgerSymbol(symbol));
    }

    private static String rebalanceLedgerSymbol(String symbol) {
        return "RBAL:" + (symbol == null ? "" : symbol.trim().toUpperCase());
    }

    private static String displaySymbol(String symbol) {
        return symbol != null && symbol.startsWith("RBAL:") ? symbol.substring("RBAL:".length()) : symbol;
    }

    private static BigDecimal averagePrice(BigDecimal qty, BigDecimal value) {
        if (qty == null || qty.signum() == 0 || value == null) {
            return BigDecimal.ZERO;
        }
        return value.divide(qty, MATH_CONTEXT).abs();
    }

    private RuntimeStatusSnapshot currentRuntimeSnapshot() {
        GridLiveRunner runner = activeRunner;
        return runner != null ? runner.snapshot() : fallbackStatusProvider.snapshot();
    }

    private boolean isCycleEnd(RuntimeStatusSnapshot snapshot) {
        return snapshot.ledgerSnapshot().netQty().signum() == 0
                && snapshot.runtimeState().state() == com.btcgrid.common.model.GridState.INIT;
    }

    static boolean shouldRecordCycleEndAfterFill(BigDecimal netQty) {
        return netQty != null && netQty.signum() == 0;
    }

    private void finalizeFlatOpenCycleIfNeeded() {
        RuntimeStatusSnapshot snapshot = fallbackStatusProvider.snapshot();
        if (snapshot == null || !isCycleEnd(snapshot) || snapshot.symbol() == null || snapshot.symbol().isBlank()) {
            return;
        }
        List<FillRecord> fills = fillStore.currentCycleFills(snapshot.symbol());
        if (fills.isEmpty()) {
            return;
        }
        FillRecord last = fills.get(fills.size() - 1);
        if (last.cumulativeQty() == null || last.cumulativeQty().signum() != 0) {
            return;
        }
        Instant repairedEndTime = last.time() == null ? Instant.now() : last.time().plusMillis(1);
        recordSpotCycleEnd(snapshot.symbol(), "flat cycle end marker repaired at startup", repairedEndTime);
        eventLogger.warn("cycle.end.repaired", Map.of(
                "symbol", snapshot.symbol(),
                "lastFillExecutionId", last.executionId() == null ? "" : last.executionId(),
                "lastFillTime", last.time() == null ? "" : last.time().toString()
        ));
    }

    private boolean canResume(RuntimeStatusSnapshot snapshot) {
        if (snapshot.workingOrders().stream().anyMatch(o -> o.status() == OrderStatus.NEW)) return true;
        GridState state = snapshot.runtimeState().state();
        return state != GridState.INIT
                && (snapshot.ledgerSnapshot().netQty().signum() != 0 || snapshot.runtimeState().activeOrderPair() != null);
    }

    private FillRecord cycleEndRecord(
            FillEvent fillEvent,
            StrategyLedgerSnapshot ledgerSnapshot,
            BigDecimal totalPnlAtFill,
            BigDecimal cumulativeQty,
            BigDecimal cumulativeValue,
            BigDecimal cumulativeFee
    ) {
        String executionId = fillEvent.executionId() == null || fillEvent.executionId().isBlank()
                ? "CYCLE_END_" + fillEvent.clientOrderId() + "_" + fillEvent.fillTime().toEpochMilli()
                : "CYCLE_END_" + fillEvent.executionId();
        return new FillRecord(
                fillEvent.fillTime().plusMillis(1),
                fillEvent.symbol(),
                "CYCLE_END",
                BigDecimal.ZERO,
                fillEvent.fillPrice(),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                fillEvent.feeCurrency(),
                cumulativeQty,
                cumulativeValue,
                cumulativeFee,
                ledgerSnapshot.netQty(),
                ledgerSnapshot.avgEntryPrice(),
                ledgerSnapshot.realizedPnl(),
                BigDecimal.ZERO,
                totalPnlAtFill,
                "CYCLE_END_" + fillEvent.clientOrderId(),
                executionId,
                configJson(lastConfig)
        );
    }

    private StartRequest inferCycleConfig(FillRecord cycleEnd, List<FillRecord> fills) {
        StartRequest defaults = StartRequest.fromConfig(baseProperties.strategyConfig());
        BigDecimal baseQty = mostCommonQty(fills).orElse(defaults.baseGridQty());
        BigDecimal maxInventoryQty = fills.stream()
                .map(FillRecord::cumulativeQty)
                .filter(value -> value != null)
                .map(BigDecimal::abs)
                .max(Comparator.naturalOrder())
                .orElse(defaults.maxInventoryQty());
        BigDecimal maxInitialSteps = fills.stream()
                .filter(fill -> ClientOrderIds.isInitialPositionOrder(fill.clientOrderId()))
                .findFirst()
                .map(fill -> baseQty.signum() == 0 ? defaults.maxInitialSteps() : fill.qty().divide(baseQty, MATH_CONTEXT))
                .orElse(defaults.maxInitialSteps());
        String entryDirection = fills.stream()
                .filter(fill -> "BUY".equals(fill.side()) || "SELL".equals(fill.side()))
                .findFirst()
                .map(fill -> "BUY".equals(fill.side()) ? "long" : "short")
                .orElse(defaults.entryDirection());
        return new StartRequest(
                defaults.category(),
                cycleEnd.symbol(),
                entryDirection,
                defaults.baseGridSpacing(),
                defaults.gridRequoteShrinkFactor(),
                baseQty,
                maxInitialSteps,
                baseQty,
                maxInventoryQty.max(baseQty),
                maxInventoryQty.max(baseQty),
                defaults.emaLength4h(),
                defaults.bollLength4h(),
                defaults.bollStdDevMultiplier(),
                defaults.pairOrderTimeoutMinutes(),
                defaults.triggerCooldownMinutes()
        );
    }

    private Optional<BigDecimal> mostCommonQty(List<FillRecord> fills) {
        return fills.stream()
                .filter(fill -> !"CYCLE_END".equals(fill.side()))
                .map(FillRecord::qty)
                .filter(qty -> qty != null && qty.signum() > 0)
                .collect(java.util.stream.Collectors.groupingBy(
                        qty -> qty.stripTrailingZeros().toPlainString(),
                        java.util.stream.Collectors.counting()
                ))
                .entrySet()
                .stream()
                .max(Map.Entry.<String, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .map(entry -> new BigDecimal(entry.getKey()));
    }

    private String configJson(GridStrategyConfig config) {
        try {
            return OBJECT_MAPPER.writeValueAsString(StartRequest.fromConfig(config));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize cycle config", e);
        }
    }

    private String profitSizingMetadataJson(
            FillEvent fillEvent,
            List<FillRecord> currentCycleFills,
            RuntimeStatusSnapshot runtimeSnapshot
    ) {
        List<WorkingOrder> workingOrders = runtimeSnapshot == null
                ? List.of()
                : runtimeSnapshot.workingOrders();
        return profitSizingMetadataJson(
                fillEvent,
                currentCycleFills,
                orderSizingReason(fillEvent, workingOrders, "profit-reduce-boost"),
                orderSizingReason(fillEvent, workingOrders, "loss-add-release"),
                orderQuantityRoundingReason(fillEvent, workingOrders)
        );
    }

    private String rebalanceProfitSizingMetadataJson(
            FillEvent fillEvent,
            List<FillRecord> currentCycleFills
    ) {
        Collection<WorkingOrder> workingOrders = rebalanceWorkingOrderRegistry.snapshot();
        return profitSizingMetadataJson(
                fillEvent,
                currentCycleFills,
                orderSizingReason(fillEvent, workingOrders, "profit-reduce-boost"),
                orderSizingReason(fillEvent, workingOrders, "loss-add-release"),
                orderQuantityRoundingReason(fillEvent, workingOrders)
        );
    }

    private String profitSizingMetadataJson(
            FillEvent fillEvent,
            List<FillRecord> currentCycleFills,
            SizingReason reduce,
            SizingReason add,
            QuantityRoundingReason rounding
    ) {
        BigDecimal cumulativeReduce = metadataSum(currentCycleFills, "profitReduceBoostExtraQty");
        BigDecimal cumulativeAdd = metadataSum(currentCycleFills, "lossAddBoostExtraQty");
        BigDecimal cumulativePermanentReduce = metadataSum(
                currentCycleFills,
                "permanentProfitReduceExtraQty"
        );
        BigDecimal reduceCarry = latestMetadataDecimal(currentCycleFills, "profitReduceCarryQty");
        BigDecimal addCarry = latestMetadataDecimal(currentCycleFills, "lossAddCarryQty");
        BigDecimal buyRoundingCarry = latestMetadataDecimal(currentCycleFills, "buyGridRoundingCarryQty");
        BigDecimal sellRoundingCarry = latestMetadataDecimal(currentCycleFills, "sellGridRoundingCarryQty");
        BigDecimal extraReduceQty = reduce == null ? BigDecimal.ZERO : reduce.scaledApplied(fillEvent.fillQty());
        BigDecimal extraAddQty = add == null ? BigDecimal.ZERO : add.scaledApplied(fillEvent.fillQty());
        BigDecimal permanentReduceQty = reduce == null
                ? BigDecimal.ZERO
                : reduce.scaledPermanentApplied(fillEvent.fillQty());
        if (reduce != null) {
            reduceCarry = reduceCarry.add(reduce.scaledIntended(fillEvent.fillQty()), MATH_CONTEXT)
                    .subtract(extraReduceQty, MATH_CONTEXT)
                    .max(BigDecimal.ZERO);
        }
        if (add != null) {
            addCarry = addCarry.add(add.scaledIntended(fillEvent.fillQty()), MATH_CONTEXT)
                    .subtract(extraAddQty, MATH_CONTEXT)
                    .max(BigDecimal.ZERO);
        }
        cumulativeReduce = cumulativeReduce.add(extraReduceQty, MATH_CONTEXT);
        cumulativeAdd = cumulativeAdd.add(extraAddQty, MATH_CONTEXT);
        cumulativePermanentReduce = cumulativePermanentReduce.add(permanentReduceQty, MATH_CONTEXT);
        BigDecimal releaseReserve = cumulativeReduce
                .subtract(cumulativePermanentReduce)
                .subtract(cumulativeAdd)
                .max(BigDecimal.ZERO);
        addCarry = addCarry.min(releaseReserve);
        if (rounding != null) {
            QuantityRoundingState updatedRounding = new QuantityRoundingState(buyRoundingCarry, sellRoundingCarry)
                    .afterFill(
                            fillEvent.side(),
                            rounding.rawQty(),
                            rounding.roundedQty(),
                            rounding.orderQty(),
                            fillEvent.fillQty()
                    );
            buyRoundingCarry = updatedRounding.buyCarryQty();
            sellRoundingCarry = updatedRounding.sellCarryQty();
        }
        if (reduce == null && add == null && cumulativeReduce.signum() <= 0
                && reduceCarry.signum() <= 0 && addCarry.signum() <= 0
                && rounding == null && buyRoundingCarry.signum() <= 0 && sellRoundingCarry.signum() <= 0) {
            return null;
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("profitReduceBoostExtraQty", extraReduceQty);
        meta.put("cumulativeProfitReduceBoostQty", cumulativeReduce);
        meta.put("permanentProfitReduceExtraQty", permanentReduceQty);
        meta.put("cumulativePermanentProfitReduceQty", cumulativePermanentReduce);
        meta.put("profitReduceCarryQty", reduceCarry);
        meta.put("lossAddBoostExtraQty", extraAddQty);
        meta.put("cumulativeLossAddBoostQty", cumulativeAdd);
        meta.put("lossAddCarryQty", addCarry);
        meta.put("profitReleaseReserveQty", releaseReserve);
        meta.put("buyGridRoundingCarryQty", buyRoundingCarry);
        meta.put("sellGridRoundingCarryQty", sellRoundingCarry);
        if (reduce != null) {
            putSizingMetadata(meta, "profitReduceBoost", reduce);
        }
        if (add != null) {
            putSizingMetadata(meta, "lossAddBoost", add);
        }
        if (rounding != null) {
            meta.put("gridRoundingRawQty", rounding.rawQty());
            meta.put("gridRoundingCarryBeforeQty", rounding.carryBeforeQty());
            meta.put("gridRoundingRoundedQty", rounding.roundedQty());
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private String inventoryReconciliationMetadataJson(List<FillRecord> currentCycleFills) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("inventoryReconciliation", true);
        meta.put("reason", "real wallet quantity differed from cycle ledger before manual flatten");
        meta.put("cumulativeProfitReduceBoostQty", latestProfitReduceBoostCumulative(currentCycleFills));
        meta.put("cumulativeLossAddBoostQty", metadataSum(currentCycleFills, "lossAddBoostExtraQty"));
        meta.put("profitReduceCarryQty", latestMetadataDecimal(currentCycleFills, "profitReduceCarryQty"));
        meta.put("lossAddCarryQty", latestMetadataDecimal(currentCycleFills, "lossAddCarryQty"));
        try {
            return OBJECT_MAPPER.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private BigDecimal latestProfitReduceBoostCumulative(List<FillRecord> fills) {
        if (fills == null || fills.isEmpty()) {
            return BigDecimal.ZERO;
        }
        for (int i = fills.size() - 1; i >= 0; i--) {
            Object value = metadataValue(fills.get(i), "cumulativeProfitReduceBoostQty");
            BigDecimal cumulative = value == null ? null : decimalOrNull(String.valueOf(value));
            if (cumulative != null) {
                return cumulative;
            }
        }
        return BigDecimal.ZERO;
    }

    private BigDecimal metadataSum(List<FillRecord> fills, String key) {
        if (fills == null || fills.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (FillRecord fill : fills) {
            total = total.add(metadataDecimal(fill, key), MATH_CONTEXT);
        }
        return total;
    }

    private BigDecimal latestMetadataDecimal(List<FillRecord> fills, String key) {
        if (fills == null || fills.isEmpty()) {
            return BigDecimal.ZERO;
        }
        for (int i = fills.size() - 1; i >= 0; i--) {
            Object value = metadataValue(fills.get(i), key);
            BigDecimal decimal = value == null ? null : decimalOrNull(String.valueOf(value));
            if (decimal != null) {
                return decimal;
            }
        }
        return BigDecimal.ZERO;
    }

    private void putSizingMetadata(Map<String, Object> meta, String prefix, SizingReason sizing) {
        meta.put(prefix + "BaseQty", sizing.baseQty());
        meta.put(prefix + "OrderQty", sizing.orderQty());
        meta.put(prefix + "IntendedQty", sizing.intendedQty());
        meta.put(prefix + "AppliedQty", sizing.appliedQty());
    }

    private SizingReason orderSizingReason(
            FillEvent fillEvent,
            Collection<WorkingOrder> workingOrders,
            String tag
    ) {
        if (fillEvent == null) {
            return null;
        }
        Optional<SizingReason> currentOrderSizing = (workingOrders == null ? List.<WorkingOrder>of() : workingOrders).stream()
                .filter(order -> order != null && fillEvent.clientOrderId() != null
                        && fillEvent.clientOrderId().equals(order.clientOrderId()))
                .map(order -> parseSizingReason(order.reason(), tag))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst();
        if (currentOrderSizing.isPresent()) {
            return currentOrderSizing.get();
        }
        return commandPlaceReason(fillEvent.clientOrderId())
                .flatMap(reason -> parseSizingReason(reason, tag))
                .orElse(null);
    }

    private QuantityRoundingReason orderQuantityRoundingReason(
            FillEvent fillEvent,
            Collection<WorkingOrder> workingOrders
    ) {
        if (fillEvent == null) {
            return null;
        }
        Optional<QuantityRoundingReason> currentOrderRounding = (workingOrders == null
                ? List.<WorkingOrder>of()
                : workingOrders).stream()
                .filter(order -> order != null && fillEvent.clientOrderId() != null
                        && fillEvent.clientOrderId().equals(order.clientOrderId()))
                .map(order -> parseQuantityRoundingReason(order.reason()))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst();
        if (currentOrderRounding.isPresent()) {
            return currentOrderRounding.get();
        }
        return commandPlaceReason(fillEvent.clientOrderId())
                .flatMap(this::parseQuantityRoundingReason)
                .orElse(null);
    }

    @SuppressWarnings("unchecked")
    private Optional<String> commandPlaceReason(String clientOrderId) {
        if (clientOrderId == null || clientOrderId.isBlank()) {
            return Optional.empty();
        }
        String cached = orderReasonCache.get(clientOrderId);
        if (cached != null) {
            return Optional.of(cached);
        }
        Path path = PathResolver.absolutePath(baseProperties.runtimeSettings().logFilePath());
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        String reason = null;
        try (var lines = Files.lines(path)) {
            var iterator = lines.iterator();
            while (iterator.hasNext()) {
                String line = iterator.next();
                if (line == null || !line.contains(clientOrderId) || !line.contains("command.place")) {
                    continue;
                }
                Map<String, Object> event = OBJECT_MAPPER.readValue(line, Map.class);
                if (!"command.place".equals(string(event.get("event")))) {
                    continue;
                }
                Object payloadValue = event.get("payload");
                if (!(payloadValue instanceof Map<?, ?> rawPayload)) {
                    continue;
                }
                Map<String, Object> payload = (Map<String, Object>) rawPayload;
                if (clientOrderId.equals(string(payload.get("clientOrderId")))) {
                    reason = string(payload.get("reason"));
                }
            }
        } catch (RuntimeException | java.io.IOException e) {
            eventLogger.warn("order.reason.lookup.failed", Map.of(
                    "clientOrderId", clientOrderId,
                    "path", path.toString(),
                    "message", e.getMessage() == null ? "" : e.getMessage()
            ));
            return Optional.empty();
        }
        if (reason == null || reason.isBlank()) {
            return Optional.empty();
        }
        orderReasonCache.put(clientOrderId, reason);
        return Optional.of(reason);
    }

    private Optional<SizingReason> parseSizingReason(String reason, String tag) {
        String marker = tag + ":";
        if (reason == null || !reason.contains(marker)) {
            return Optional.empty();
        }
        String payload = reason.substring(reason.indexOf(marker) + marker.length());
        int end = payload.indexOf('|');
        if (end >= 0) {
            payload = payload.substring(0, end);
        }
        BigDecimal baseQty = null;
        BigDecimal orderQty = null;
        BigDecimal intendedQty = null;
        BigDecimal appliedQty = null;
        BigDecimal permanentAppliedQty = BigDecimal.ZERO;
        for (String token : payload.split(",")) {
            String[] parts = token.split("=", 2);
            if (parts.length != 2) {
                continue;
            }
            if ("base".equals(parts[0])) {
                baseQty = decimalOrNull(parts[1]);
            } else if ("order".equals(parts[0]) || "boosted".equals(parts[0])) {
                orderQty = decimalOrNull(parts[1]);
            } else if ("intended".equals(parts[0])) {
                intendedQty = decimalOrNull(parts[1]);
            } else if ("applied".equals(parts[0])) {
                appliedQty = decimalOrNull(parts[1]);
            } else if ("permanent".equals(parts[0])) {
                permanentAppliedQty = decimalOrNull(parts[1]);
            }
        }
        if (baseQty == null || orderQty == null || orderQty.compareTo(baseQty) < 0) {
            return Optional.empty();
        }
        if (appliedQty == null) {
            appliedQty = orderQty.subtract(baseQty).max(BigDecimal.ZERO);
        }
        if (intendedQty == null) {
            intendedQty = appliedQty;
        }
        if (permanentAppliedQty == null) {
            permanentAppliedQty = BigDecimal.ZERO;
        }
        return Optional.of(new SizingReason(
                baseQty,
                orderQty,
                intendedQty,
                appliedQty,
                permanentAppliedQty
        ));
    }

    private Optional<QuantityRoundingReason> parseQuantityRoundingReason(String reason) {
        String marker = "qty-rounding:";
        if (reason == null || !reason.contains(marker)) {
            return Optional.empty();
        }
        String payload = reason.substring(reason.indexOf(marker) + marker.length());
        int end = payload.indexOf('|');
        if (end >= 0) {
            payload = payload.substring(0, end);
        }
        BigDecimal rawQty = null;
        BigDecimal carryBeforeQty = null;
        BigDecimal roundedQty = null;
        BigDecimal orderQty = null;
        for (String token : payload.split(",")) {
            String[] parts = token.split("=", 2);
            if (parts.length != 2) {
                continue;
            }
            if ("raw".equals(parts[0])) {
                rawQty = decimalOrNull(parts[1]);
            } else if ("carry".equals(parts[0])) {
                carryBeforeQty = decimalOrNull(parts[1]);
            } else if ("rounded".equals(parts[0])) {
                roundedQty = decimalOrNull(parts[1]);
            } else if ("order".equals(parts[0])) {
                orderQty = decimalOrNull(parts[1]);
            }
        }
        if (rawQty == null || carryBeforeQty == null || roundedQty == null || orderQty == null
                || orderQty.signum() <= 0) {
            return Optional.empty();
        }
        return Optional.of(new QuantityRoundingReason(rawQty, carryBeforeQty, roundedQty, orderQty));
    }

    private BigDecimal metadataDecimal(FillRecord record, String key) {
        Object value = record == null ? null : metadataValue(record, key);
        if (value == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal decimal = decimalOrNull(String.valueOf(value));
        return decimal == null ? BigDecimal.ZERO : decimal;
    }

    private BigDecimal decimalOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private record SizingReason(
            BigDecimal baseQty,
            BigDecimal orderQty,
            BigDecimal intendedQty,
            BigDecimal appliedQty,
            BigDecimal permanentAppliedQty
    ) {
        private BigDecimal scaledIntended(BigDecimal fillQty) {
            return scaled(intendedQty, fillQty);
        }

        private BigDecimal scaledApplied(BigDecimal fillQty) {
            return scaled(appliedQty, fillQty);
        }

        private BigDecimal scaledPermanentApplied(BigDecimal fillQty) {
            return scaled(permanentAppliedQty, fillQty);
        }

        private BigDecimal scaled(BigDecimal value, BigDecimal fillQty) {
            if (fillQty == null || fillQty.signum() <= 0 || orderQty.signum() <= 0 || value.signum() <= 0) {
                return BigDecimal.ZERO;
            }
            BigDecimal fillRatio = fillQty.divide(orderQty, MathContext.DECIMAL64).min(BigDecimal.ONE);
            return value.multiply(fillRatio, MathContext.DECIMAL64);
        }
    }

    private record QuantityRoundingReason(
            BigDecimal rawQty,
            BigDecimal carryBeforeQty,
            BigDecimal roundedQty,
            BigDecimal orderQty
    ) {
    }

    private BigDecimal fillValue(FillEvent fillEvent) {
        if (fillEvent.fillValue() != null && fillEvent.fillValue().signum() != 0) {
            return fillEvent.fillValue();
        }
        return fillEvent.fillQty().multiply(fillEvent.fillPrice(), MATH_CONTEXT);
    }

    private static String quoteCoin(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return null;
        }
        String upper = symbol.trim().toUpperCase();
        for (String quote : List.of("USDT", "USDC", "USD", "BTC", "ETH")) {
            if (upper.endsWith(quote) && upper.length() > quote.length()) {
                return quote;
            }
        }
        return null;
    }

    private BigDecimal cumulativeProfit(
            BigDecimal cumulativeQty,
            BigDecimal cumulativeValue,
            BigDecimal cumulativeFee,
            BigDecimal lastPrice
    ) {
        return cumulativeQty.multiply(lastPrice, MATH_CONTEXT)
                .subtract(cumulativeValue, MATH_CONTEXT)
                .subtract(cumulativeFee, MATH_CONTEXT);
    }

    private long toEpochMillis(Instant instant) {
        return instant == null ? 0L : instant.toEpochMilli();
    }

    private String symbolFor(String clientOrderId, String requestedSymbol, RuntimeStatusSnapshot snapshot) {
        if (requestedSymbol != null && !requestedSymbol.isBlank()) {
            return requestedSymbol.trim().toUpperCase();
        }
        if (snapshot != null && snapshot.workingOrders() != null) {
            for (WorkingOrder order : snapshot.workingOrders()) {
                if (clientOrderId.equals(order.clientOrderId())) {
                    return order.symbol();
                }
            }
        }
        return lastConfig.symbol();
    }

    public record CancelOrderRequest(String symbol, String clientOrderId) {
    }

    public record PageResult<T>(List<T> items, int limit, int offset, boolean hasMore) {
    }

    public record RebalanceCyclesPage(
            List<Map<String, Object>> items,
            int limit,
            int offset,
            boolean hasMore,
            long total,
            Map<String, Object> summary
    ) {
    }

    public record RebalanceConfigRequest(
            boolean enabled,
            String mode,
            String autoMinTotalBtc,
            String autoBaseGridQty,
            String autoInitialSteps,
            String category,
            String symbol,
            String accountType,
            String baseCoin,
            String quoteCoin,
            String priceTargets,
            String ratioThreshold,
            String baseGridSpacing,
            String gridRequoteShrinkFactor,
            String baseGridQty,
            String maxInitialSteps,
            String maxOrderQty,
            String maxInventoryQty,
            String priceOffsetRatio,
            String bandHysteresisRatio,
            String orderTtlMinutes,
            String confirmationSamples,
            String configFilePath,
            String stateFilePath
    ) {
        public static RebalanceConfigRequest from(RebalanceSettings settings) {
            return new RebalanceConfigRequest(
                    settings.enabled(),
                    settings.mode().configValue(),
                    settings.autoMinTotalBtc().stripTrailingZeros().toPlainString(),
                    settings.autoBaseGridQty().stripTrailingZeros().toPlainString(),
                    settings.autoInitialSteps().stripTrailingZeros().toPlainString(),
                    settings.category().name().toLowerCase(),
                    settings.symbol(),
                    settings.accountType(),
                    settings.baseCoin(),
                    settings.quoteCoin(),
                    formatBands(settings.bands()),
                    settings.ratioThreshold().stripTrailingZeros().toPlainString(),
                    settings.baseGridSpacing().stripTrailingZeros().toPlainString(),
                    settings.gridRequoteShrinkFactor().stripTrailingZeros().toPlainString(),
                    settings.baseGridQty().stripTrailingZeros().toPlainString(),
                    settings.maxInitialSteps().stripTrailingZeros().toPlainString(),
                    settings.maxOrderQty().stripTrailingZeros().toPlainString(),
                    settings.maxInventoryQty().stripTrailingZeros().toPlainString(),
                    settings.priceOffsetRatio().stripTrailingZeros().toPlainString(),
                    settings.bandHysteresisRatio().stripTrailingZeros().toPlainString(),
                    String.valueOf(settings.orderTtl().toMinutes()),
                    String.valueOf(settings.confirmationSamples()),
                    settings.configFilePath(),
                    settings.stateFilePath()
            );
        }

        public RebalanceConfigRequest normalized() {
            RebalanceMode nextMode = RebalanceMode.fromConfig(mode);
            String nextCategory = blankDefault(category, "spot").trim().toLowerCase();
            ProductCategory.fromConfig(nextCategory);
            validateDecimal("autoMinTotalBtc", autoMinTotalBtc, BigDecimal.ZERO, null);
            validateDecimal("autoBaseGridQty", autoBaseGridQty, BigDecimal.ZERO, null);
            validateDecimal("autoInitialSteps", autoInitialSteps, BigDecimal.ZERO, null);
            validatePriceTargets(priceTargets);
            validateDecimal("ratioThreshold", ratioThreshold, BigDecimal.ZERO, BigDecimal.ONE);
            validateDecimal("baseGridSpacing", baseGridSpacing, BigDecimal.ZERO, null);
            validateDecimal("gridRequoteShrinkFactor", gridRequoteShrinkFactor, BigDecimal.ZERO, BigDecimal.ONE);
            validateDecimal("baseGridQty", baseGridQty, BigDecimal.ZERO, null);
            validateDecimal("maxInitialSteps", maxInitialSteps, BigDecimal.ZERO, null);
            validateDecimal("maxOrderQty", maxOrderQty, BigDecimal.ZERO, null);
            validateDecimal("maxInventoryQty", maxInventoryQty, BigDecimal.ZERO, null);
            validateDecimal("priceOffsetRatio", priceOffsetRatio, BigDecimal.ZERO, BigDecimal.ONE);
            validateDecimal("bandHysteresisRatio", bandHysteresisRatio, BigDecimal.ZERO, BigDecimal.ONE);
            validateInteger("orderTtlMinutes", orderTtlMinutes, 0);
            validateInteger("confirmationSamples", confirmationSamples, 1);
            return new RebalanceConfigRequest(
                    enabled,
                    nextMode.configValue(),
                    blankDefault(autoMinTotalBtc, "6").trim(),
                    blankDefault(autoBaseGridQty, "0.003").trim(),
                    blankDefault(autoInitialSteps, "5").trim(),
                    nextCategory,
                    blankDefault(symbol, "BTCUSDT").trim().toUpperCase(),
                    blankDefault(accountType, "UNIFIED").trim().toUpperCase(),
                    blankDefault(baseCoin, "BTC").trim().toUpperCase(),
                    blankDefault(quoteCoin, "USDT").trim().toUpperCase(),
                    blankDefault(priceTargets, "0:0").trim(),
                    blankDefault(ratioThreshold, "0.01").trim(),
                    blankDefault(baseGridSpacing, "0.0016").trim(),
                    blankDefault(gridRequoteShrinkFactor, "0.85").trim(),
                    blankDefault(baseGridQty, "0.001").trim(),
                    blankDefault(maxInitialSteps, "5").trim(),
                    blankDefault(maxOrderQty, "0.001").trim(),
                    blankDefault(maxInventoryQty, "0.15").trim(),
                    blankDefault(priceOffsetRatio, "0.001").trim(),
                    blankDefault(bandHysteresisRatio, "0.001").trim(),
                    blankDefault(orderTtlMinutes, "15").trim(),
                    blankDefault(confirmationSamples, "3").trim(),
                    configFilePath,
                    stateFilePath
            );
        }

        private static String formatBands(List<RebalanceBand> bands) {
            if (bands == null || bands.isEmpty()) {
                return "0:0";
            }
            List<String> tokens = new ArrayList<>();
            for (RebalanceBand band : bands) {
                tokens.add(band.priceFloor().stripTrailingZeros().toPlainString()
                        + ":" + band.targetRatio().stripTrailingZeros().toPlainString());
            }
            return String.join(",", tokens);
        }

        private static void validatePriceTargets(String raw) {
            String value = blankDefault(raw, "0:0");
            for (String token : value.split(",")) {
                String[] parts = token.trim().split(":");
                if (parts.length != 2) {
                    throw new IllegalArgumentException("priceTargets 格式应为 price:ratio，用逗号分隔");
                }
                validateDecimal("price", parts[0], BigDecimal.ZERO, null);
                validateDecimal("ratio", parts[1], BigDecimal.ZERO, BigDecimal.ONE);
            }
        }

        private static String blankDefault(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }

        private static void validateDecimal(String name, String raw, BigDecimal min, BigDecimal max) {
            BigDecimal value = new BigDecimal(blankDefault(raw, "0").trim());
            if (min != null && value.compareTo(min) < 0) {
                throw new IllegalArgumentException(name + " 不能小于 " + min);
            }
            if (max != null && value.compareTo(max) > 0) {
                throw new IllegalArgumentException(name + " 不能大于 " + max);
            }
        }

        private static void validateInteger(String name, String raw, int min) {
            int value = Integer.parseInt(blankDefault(raw, String.valueOf(min)).trim());
            if (value < min) {
                throw new IllegalArgumentException(name + " 不能小于 " + min);
            }
        }
    }

    public record FlattenStopStatus(
            String state,
            boolean running,
            Instant startedAt,
            Instant finishedAt,
            String message
    ) {
        private static FlattenStopStatus idle() {
            return new FlattenStopStatus("IDLE", false, null, null, "");
        }

        private static FlattenStopStatus running(Instant startedAt, String message) {
            return new FlattenStopStatus("RUNNING", true, startedAt, null, message);
        }

        private static FlattenStopStatus completed(Instant startedAt, Instant finishedAt, String message) {
            return new FlattenStopStatus("COMPLETED", false, startedAt, finishedAt, message);
        }

        private static FlattenStopStatus pending(Instant startedAt, Instant finishedAt, String message) {
            return new FlattenStopStatus(
                    "PENDING_CONFIRMATION",
                    false,
                    startedAt,
                    finishedAt,
                    message == null || message.isBlank() ? "停止待确认，保留监控" : message
            );
        }
    }

    public record StartRequest(
            String category,
            String symbol,
            String entryDirection,
            BigDecimal baseGridSpacing,
            BigDecimal gridRequoteShrinkFactor,
            BigDecimal baseGridQty,
            BigDecimal maxInitialSteps,
            BigDecimal maxOrderQty,
            BigDecimal maxInventoryQty,
            BigDecimal maxDirectionalInventoryQty,
            Integer emaLength4h,
            Integer bollLength4h,
            BigDecimal bollStdDevMultiplier,
            Integer pairOrderTimeoutMinutes,
            Integer triggerCooldownMinutes
    ) {
        public static StartRequest fromConfig(GridStrategyConfig config) {
            return new StartRequest(
                    config.category().name().toLowerCase(),
                    config.symbol(),
                    directionText(config.entryDirection()),
                    config.baseGridSpacing(),
                    config.gridRequoteShrinkFactor(),
                    config.baseGridQty(),
                    config.maxInitialSteps(),
                    config.maxOrderQty(),
                    config.maxInventoryQty(),
                    config.maxDirectionalInventoryQty(),
                    config.emaLength4h(),
                    config.bollLength4h(),
                    config.bollStdDevMultiplier(),
                    (int) config.pairOrderTimeout().toMinutes(),
                    (int) config.triggerCooldown().toMinutes()
            );
        }

        private GridStrategyConfig toConfig(GridStrategyConfig defaults) {
            return new GridStrategyConfig(
                    categoryOr(category, defaults.category()),
                    stringOr(symbol, defaults.symbol()),
                    entryDirectionOr(entryDirection, defaults.entryDirection()),
                    decimalOr(baseGridSpacing, defaults.baseGridSpacing()),
                    decimalOr(gridRequoteShrinkFactor, defaults.gridRequoteShrinkFactor()),
                    decimalOr(baseGridQty, defaults.baseGridQty()),
                    decimalOr(maxInitialSteps, defaults.maxInitialSteps()),
                    decimalOr(maxOrderQty, defaults.maxOrderQty()),
                    decimalOr(maxInventoryQty, defaults.maxInventoryQty()),
                    decimalOr(maxDirectionalInventoryQty, defaults.maxDirectionalInventoryQty()),
                    defaults.maxConsecutiveSameSideFills(),
                    intOr(emaLength4h, defaults.emaLength4h()),
                    intOr(bollLength4h, defaults.bollLength4h()),
                    decimalOr(bollStdDevMultiplier, defaults.bollStdDevMultiplier()),
                    defaults.deinventoryPnlThresholdRate(),
                    defaults.deinventoryBoostSlope(),
                    defaults.deinventoryBoostCap(),
                    true,
                    Duration.ofMinutes(intOr(pairOrderTimeoutMinutes, (int) defaults.pairOrderTimeout().toMinutes())),
                    Duration.ofMinutes(intOr(triggerCooldownMinutes, (int) defaults.triggerCooldown().toMinutes()))
            );
        }

        private static String stringOr(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value.trim().toUpperCase();
        }

        private static ProductCategory categoryOr(String value, ProductCategory fallback) {
            return value == null || value.isBlank() ? fallback : ProductCategory.fromConfig(value);
        }

        private static String directionText(EntryDirection direction) {
            return switch (direction) {
                case SHORT_ONLY -> "short";
                case BOTH -> "both";
                case LONG_ONLY -> "long";
                case SPOT_LONG_ONLY -> "spot_long_only";
            };
        }

        private static EntryDirection entryDirectionOr(String value, EntryDirection fallback) {
            return value == null || value.isBlank() ? fallback : EntryDirection.fromConfig(value);
        }

        private static BigDecimal decimalOr(BigDecimal value, BigDecimal fallback) {
            return value == null ? fallback : value;
        }

        private static int intOr(Integer value, int fallback) {
            return value == null ? fallback : value;
        }
    }
}
