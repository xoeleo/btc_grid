package com.btcgrid.app;

import com.btcgrid.bybit.adapter.BybitPrivateStreamGateway;
import com.btcgrid.bybit.adapter.BybitFundingFeeQueryGateway;
import com.btcgrid.bybit.adapter.BybitOrderQueryGateway;
import com.btcgrid.bybit.adapter.BybitRateLimitException;
import com.btcgrid.common.live.PrivateExecutionListener;
import com.btcgrid.common.live.PrivateFundingFeeListener;
import com.btcgrid.common.live.PrivateOrderListener;
import com.btcgrid.common.live.PrivateStreamLifecycleListener;
import com.btcgrid.common.model.FillEvent;
import com.btcgrid.common.model.FundingFeeEvent;
import com.btcgrid.common.model.OrderStatus;
import com.btcgrid.common.model.OrderUpdateEvent;
import com.btcgrid.common.model.WorkingOrder;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class RebalanceLiveRunner implements AutoCloseable, PrivateExecutionListener, PrivateFundingFeeListener, PrivateOrderListener, PrivateStreamLifecycleListener {

    private static final Duration OPEN_ORDER_VISIBILITY_GRACE = Duration.ofSeconds(10);
    private static final Duration FUNDING_FEE_QUERY_WINDOW = Duration.ofDays(7).minusMillis(1);
    private static final Duration FUNDING_FEE_RECONCILE_OVERLAP = Duration.ofMinutes(1);
    private static final Duration EXECUTION_HISTORY_LOOKBACK = Duration.ofDays(7);
    private static final long MAX_EXECUTION_BACKOFF_SECONDS = 30;

    private final RebalanceService rebalanceService;
    private final BybitPrivateStreamGateway privateStreamGateway;
    private final BybitOrderQueryGateway orderQueryGateway;
    private final BybitFundingFeeQueryGateway fundingFeeQueryGateway;
    private final WorkingOrderRegistry workingOrderRegistry;
    private final EventLogger eventLogger;
    private final AlertService alertService;
    private final Duration pollInterval;
    private final Consumer<FillEvent> fillObserver;
    private final Consumer<FundingFeeEvent> fundingFeeObserver;
    private final String symbol;
    private final Set<String> processedExecutionIds = ConcurrentHashMap.newKeySet();
    private final Set<String> processedFundingFeeIds = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> missingOpenOrderObservations = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "rebalance-live-runner");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final AtomicBoolean privateStreamConnected = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private final AtomicReference<Instant> lastPrivateStreamMessageAt = new AtomicReference<>(Instant.EPOCH);
    private final AtomicReference<Instant> fundingFeeReconcileStart = new AtomicReference<>();
    private volatile ScheduledFuture<?> reconnectFuture;
    private record TerminalRefresh(Instant createdAt, java.math.BigDecimal executedQty) { }
    private final Map<String,TerminalRefresh> terminalRefreshes = new ConcurrentHashMap<>();
    private final AtomicBoolean terminalRefreshQueued = new AtomicBoolean(false);
    private final AtomicBoolean initialPollComplete = new AtomicBoolean(false);
    private final AtomicInteger terminalRefreshRetries = new AtomicInteger();
    // Accessed by the initial poll and then by the single runner thread.
    private final Set<String> reconciledTerminalOrders = new HashSet<>();
    private long executionBackoffSeconds;
    private volatile Instant executionHistoryRetryAt = Instant.EPOCH;

    public RebalanceLiveRunner(
            RebalanceService rebalanceService,
            BybitPrivateStreamGateway privateStreamGateway,
            WorkingOrderRegistry workingOrderRegistry,
            EventLogger eventLogger,
            AlertService alertService,
            Duration pollInterval
    ) {
        this(
                rebalanceService,
                privateStreamGateway,
                null,
                null,
                workingOrderRegistry,
                eventLogger,
                alertService,
                pollInterval,
                fillEvent -> {
                },
                fundingFeeEvent -> {
                }
        );
    }

    public RebalanceLiveRunner(
            RebalanceService rebalanceService,
            BybitPrivateStreamGateway privateStreamGateway,
            BybitOrderQueryGateway orderQueryGateway,
            BybitFundingFeeQueryGateway fundingFeeQueryGateway,
            WorkingOrderRegistry workingOrderRegistry,
            EventLogger eventLogger,
            AlertService alertService,
            Duration pollInterval,
            Consumer<FillEvent> fillObserver,
            Consumer<FundingFeeEvent> fundingFeeObserver
    ) {
        this.rebalanceService = rebalanceService;
        this.privateStreamGateway = privateStreamGateway;
        this.orderQueryGateway = orderQueryGateway;
        this.fundingFeeQueryGateway = fundingFeeQueryGateway;
        this.workingOrderRegistry = workingOrderRegistry;
        this.eventLogger = eventLogger;
        this.alertService = alertService;
        this.pollInterval = pollInterval == null || pollInterval.isZero() ? Duration.ofSeconds(15) : pollInterval;
        this.fillObserver = fillObserver == null ? fillEvent -> {
        } : fillObserver;
        this.fundingFeeObserver = fundingFeeObserver == null ? fundingFeeEvent -> {
        } : fundingFeeObserver;
        this.symbol = rebalanceService.symbol();
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        privateStreamGateway.connect(this, this, this, this);
        eventLogger.info("rebalance.live.start", Map.of("pollSeconds", pollInterval.toSeconds()));
        pollOnce();
        initialPollComplete.set(true);
        queueTerminalRefresh();
        scheduler.scheduleAtFixedRate(this::pollOnce, pollInterval.toSeconds(), pollInterval.toSeconds(), TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(this::checkPrivateStreamFreshness, 30, 30, TimeUnit.SECONDS);
    }

    public boolean isRunning() {
        return running.get() && !shutdown.get();
    }

    Map<RebalanceMonitorRule.Interval, RebalanceMonitorBands.Band> currentMonitorBands() {
        return rebalanceService.currentMonitorBands();
    }

    @Override
    public void onExecution(FillEvent fillEvent) {
        handleExecution(fillEvent, "rebalance-stream");
    }

    @Override
    public void onFundingFee(FundingFeeEvent fundingFeeEvent) {
        handleFundingFee(fundingFeeEvent, "rebalance-stream");
    }

    @Override
    public void onOrderUpdate(OrderUpdateEvent orderUpdateEvent) {
        if (orderUpdateEvent == null || !symbol.equalsIgnoreCase(orderUpdateEvent.symbol())
                || !RebalanceService.isRebalanceClientOrder(orderUpdateEvent.clientOrderId())) {
            return;
        }
        WorkingOrder previous = workingOrderRegistry.snapshot().stream()
                .filter(o -> o.clientOrderId().equals(orderUpdateEvent.clientOrderId())).findFirst().orElse(null);
        workingOrderRegistry.applyUpdate(orderUpdateEvent);
        rebalanceService.onOrderUpdate(
                orderUpdateEvent.symbol(),
                orderUpdateEvent.clientOrderId(),
                orderUpdateEvent.status(),
                orderUpdateEvent.updatedAt()
        );
        java.math.BigDecimal executed = orderUpdateEvent.cumExecQty() == null
                ? java.math.BigDecimal.ZERO : orderUpdateEvent.cumExecQty();
        boolean newEvidence = previous != null && (previous.status() == OrderStatus.NEW
                || executed.compareTo(previous.cumulativeExecutedQty() == null
                        ? java.math.BigDecimal.ZERO : previous.cumulativeExecutedQty()) > 0);
        if (newEvidence && orderUpdateEvent.status() != OrderStatus.NEW && previous.createdAt() != null) {
            terminalRefreshes.merge(orderUpdateEvent.clientOrderId(),new TerminalRefresh(previous.createdAt(),executed),
                    (a,b) -> new TerminalRefresh(a.createdAt().isBefore(b.createdAt()) ? a.createdAt() : b.createdAt(),
                            a.executedQty().max(b.executedQty())));
            terminalRefreshRetries.set(0);
            queueTerminalRefresh();
        }
    }

    private void queueTerminalRefresh() {
        if (!isRunning() || !initialPollComplete.get() || terminalRefreshes.isEmpty()
                || !terminalRefreshQueued.compareAndSet(false,true)) return;
        try {
            long delayMillis = Math.max(0, Duration.between(Instant.now(), executionHistoryRetryAt).toMillis() + 1);
            scheduler.schedule(this::refreshAfterTerminalOrders, delayMillis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            terminalRefreshQueued.set(false);
            if (!shutdown.get()) throw e;
        }
    }

    private void refreshAfterTerminalOrders() {
        if (Instant.now().isBefore(executionHistoryRetryAt)) {
            terminalRefreshQueued.set(false);
            queueTerminalRefresh();
            return;
        }
        Map<String,TerminalRefresh> batch = Map.copyOf(terminalRefreshes);
        boolean completed = false;
        try {
            if (!isRunning() || batch.isEmpty() || !privateStreamConnected.get()) return;
            if (orderQueryGateway == null) throw new IllegalStateException("missing execution query gateway");
            Instant from = batch.values().stream().map(TerminalRefresh::createdAt).min(Instant::compareTo).orElseThrow().minusSeconds(1);
            Set<String> ids = workingOrderRegistry.snapshot().stream()
                    .filter(o -> symbol.equalsIgnoreCase(o.symbol()))
                    .filter(o -> RebalanceService.isRebalanceClientOrder(o.clientOrderId()))
                    .filter(o -> o.createdAt() != null && !o.createdAt().isBefore(from))
                    .map(WorkingOrder::clientOrderId).collect(Collectors.toSet());
            Set<String> executionQueryIds = new HashSet<>(ids);
            executionQueryIds.removeAll(reconciledTerminalOrders);
            executionQueryIds.addAll(batch.keySet());
            ids.addAll(batch.keySet());
            List<FillEvent> executions = fetchExecutionHistory(executionQueryIds, from, Instant.now());
            for (Map.Entry<String,TerminalRefresh> target : batch.entrySet()) {
                java.math.BigDecimal found = executions.stream()
                        .filter(f -> target.getKey().equals(f.clientOrderId()))
                        .collect(Collectors.toMap(FillEvent::executionId,FillEvent::fillQty,(a,b) -> a.max(b)))
                        .values().stream().reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add);
                if (found.compareTo(target.getValue().executedQty()) < 0)
                    throw new IllegalStateException("terminal order executions not yet visible: " + target.getKey());
            }
            executions.forEach(f -> handleExecution(f,"rebalance-terminal-reconcile"));
            if (workingOrderRegistry.hasPendingCancellation()) return;
            // A partial execution can precede the order's terminal callback. Never overlap its remainder.
            for (WorkingOrder remote : orderQueryGateway.fetchOpenOrders(symbol)) {
                if (remote.status() != OrderStatus.NEW || !ids.contains(remote.clientOrderId())) continue;
                boolean terminalLocally = workingOrderRegistry.snapshot().stream().anyMatch(o ->
                        o.clientOrderId().equals(remote.clientOrderId()) && o.status() != OrderStatus.NEW);
                if (terminalLocally) return;
            }
            // Use the usual ratio/range/funding/exit gates, with fresh market and account snapshots.
            rebalanceService.onPoll();
            reconciledTerminalOrders.addAll(batch.keySet());
            batch.forEach((id,target) -> terminalRefreshes.remove(id,target));
            completed = true;
            eventLogger.info("rebalance.terminal-refresh.complete",Map.of("orders",batch.size()));
        } catch (RuntimeException e) {
            eventLogger.warn("rebalance.terminal-refresh.deferred",Map.of("message",String.valueOf(e.getMessage())));
        } finally {
            terminalRefreshQueued.set(false);
            // Coalesce duplicate callbacks; a callback arriving during work gets one later pass.
            if (completed) {
                terminalRefreshRetries.set(0);
                queueTerminalRefresh();
            } else if (isRunning() && !terminalRefreshes.isEmpty() && terminalRefreshRetries.incrementAndGet() <= 3) {
                scheduler.schedule(this::queueTerminalRefresh,250,TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override
    public void onConnected() {
        lastPrivateStreamMessageAt.set(Instant.now());
        eventLogger.info("rebalance.private-stream.connected", Map.of());
    }

    @Override
    public void onDisconnected(int code, String reason) {
        privateStreamConnected.set(false);
        eventLogger.warn("rebalance.private-stream.disconnected", Map.of(
                "code", code,
                "reason", reason == null ? "" : reason
        ));
        scheduleReconnect();
    }

    @Override
    public void onStreamError(Throwable throwable) {
        String message = throwable == null || throwable.getMessage() == null ? "unknown private stream error" : throwable.getMessage();
        privateStreamConnected.set(false);
        eventLogger.error("rebalance.private-stream.error", Map.of("message", message));
        alertService.warning("REBALANCE_PRIVATE_STREAM_ERROR", "Rebalance private stream error", Map.of("message", message));
        scheduleReconnect();
    }

    @Override
    public void onMessageReceived(String op, String topic) {
        lastPrivateStreamMessageAt.set(Instant.now());
    }

    @Override
    public void onSubscribed() {
        privateStreamConnected.set(true);
        cancelPendingReconnect();
        reconnectAttempts.set(0);
        lastPrivateStreamMessageAt.set(Instant.now());
        eventLogger.info("rebalance.private-stream.subscribed", Map.of());
    }

    private void cancelPendingReconnect() {
        ScheduledFuture<?> pending = reconnectFuture;
        if (pending != null) {
            pending.cancel(false);
            reconnectFuture = null;
        }
    }

    @Override
    public void close() {
        shutdown.set(true);
        running.set(false);
        scheduler.shutdownNow();
        privateStreamGateway.close();
        eventLogger.info("rebalance.live.stopped", Map.of());
    }

    private void pollOnce() {
        if (!isRunning()) {
            return;
        }
        try {
            RebalanceCycleContinuation context = rebalanceService.continuation();
            if (context != null && !context.ready())
                rebalanceService.verifyContinuationFunding(() -> reconcileContinuationFunding(context));
            reconcileFundingFees();
            if (!terminalRefreshQueued.get() || !privateStreamConnected.get()) {
                reconcileMissingExecutions();
            }
            reconcileOpenOrders();
            if (terminalRefreshes.isEmpty()) rebalanceService.onPoll();
            else { terminalRefreshRetries.set(0); queueTerminalRefresh(); }
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.live.poll.failed", Map.of("message", e.getMessage()));
            alertService.warning("REBALANCE_LIVE_POLL_FAILED", "Rebalance live polling failed", Map.of("message", e.getMessage()));
        }
    }

    public Map<String,Object> previewEndedCycle(List<FillRecord> fills, FillRecord end, java.math.BigDecimal baseGridQty) {
        assertContinuationReady();
        if(orderQueryGateway!=null && !orderQueryGateway.fetchOpenOrders(symbol).isEmpty())
            throw new IllegalStateException("交易所仍有挂单，暂不能续跑历史 Cycle");
        return rebalanceService.previewEndedCycle(fills, end, baseGridQty);
    }

    public void suspendOrderPlacement() {
        rebalanceService.suspendOrderPlacement();
    }

    public java.math.BigDecimal activeBaseGridQty() {
        return rebalanceService.activeBaseGridQty();
    }

    public void ignoreHistoricalExecutions(Set<String> executionIds) {
        processedExecutionIds.addAll(executionIds);
        rebalanceService.ignoreHistoricalExecutions(executionIds);
    }

    public void assertContinuationReady() {
        if (!isRunning()) throw new IllegalStateException("再平衡监控尚未运行，无法续跑");
        if (orderQueryGateway == null || fundingFeeQueryGateway == null)
            throw new IllegalStateException("缺少交易所订单或资金费查询入口，无法续跑");
        if (!privateStreamConnected.get())
            throw new IllegalStateException("私有成交流尚未订阅就绪，无法续跑");
        Instant lastMessage = lastPrivateStreamMessageAt.get();
        if (lastMessage == null || lastMessage.isBefore(Instant.now().minusSeconds(60)))
            throw new IllegalStateException("私有成交流心跳超过 60 秒未更新，无法续跑");
    }

    public void continueEndedCycle(List<FillRecord> fills, FillRecord end,
            RebalanceCycleContinuation continuation, Runnable commit) {
        assertContinuationReady();
        // Query all orders for this symbol, not only our locally tracked pair.
        if (!orderQueryGateway.fetchOpenOrders(symbol).isEmpty())
            throw new IllegalStateException("交易所仍有挂单，无法接回已结束 Cycle");
        rebalanceService.continueEndedCycle(fills,end,continuation,commit,
                () -> reconcileContinuationFunding(continuation));
    }

    private void reconcileContinuationFunding(RebalanceCycleContinuation context) {
        if (fundingFeeQueryGateway == null) throw new IllegalStateException("缺少资金费核对入口");
        processedFundingFeeIds.clear();
        Instant now = Instant.now();
        for (FundingFeeQueryWindow window : fundingFeeQueryWindows(context.pausedAt(),now)) {
            for (FundingFeeEvent fee : fundingFeeQueryGateway.fetchFundingFees(symbol,
                    window.startInclusive(),window.endInclusive()))
                handleFundingFee(fee,"rebalance-continuation-reconcile");
        }
        fundingFeeReconcileStart.set(now.minus(FUNDING_FEE_RECONCILE_OVERLAP));
    }

    public void requestManualCycleExit() {
        rebalanceService.requestManualCycleExit();
    }

    public java.math.BigDecimal requestManualReduction() {
        return rebalanceService.requestManualReduction();
    }

    public java.math.BigDecimal requestManualAddition() {
        return rebalanceService.requestManualAddition();
    }

    public boolean isManualAdjustmentOrder(String clientOrderId) {
        return rebalanceService.isManualAdjustmentOrder(clientOrderId);
    }

    public java.math.BigDecimal gridReferencePrice() {
        return rebalanceService.gridReferencePrice();
    }

    public boolean resumeAfterManualCycleExit() {
        return rebalanceService.resumeAfterManualCycleExit();
    }

    private boolean handleExecution(FillEvent fillEvent, String source) {
        if (fillEvent == null || !RebalanceService.isRebalanceClientOrder(fillEvent.clientOrderId())) {
            return false;
        }
        if (fillEvent.executionId() != null
                && !fillEvent.executionId().isBlank()
                && !processedExecutionIds.add(fillEvent.executionId())) {
            return false;
        }
        if (rebalanceService.onExecution(fillEvent, source, () -> fillObserver.accept(fillEvent))) {
            if (source != null && source.startsWith("rebalance-rest-reconcile") && privateStreamConnected.get()) {
                privateStreamConnected.set(false);
                eventLogger.warn("rebalance.private-stream.missed-execution", Map.of(
                        "source", source,
                        "executionId", fillEvent.executionId(),
                        "clientOrderId", fillEvent.clientOrderId()
                ));
                scheduleReconnect();
            }
            return true;
        }
        return false;
    }

    private void scheduleReconnect() {
        if (!running.get() || shutdown.get()) {
            return;
        }
        if (reconnectFuture != null && !reconnectFuture.isDone()) {
            return;
        }
        int attempt = reconnectAttempts.incrementAndGet();
        boolean slowRetry = attempt > 20;
        if (attempt == 21) {
            alertService.warning(
                    "REBALANCE_PRIVATE_STREAM_RECONNECT_EXHAUSTED",
                    "Rebalance private stream fast reconnect attempts exhausted; continuing with slow retries",
                    Map.of("attempts", attempt)
            );
        }
        long delaySeconds = slowRetry ? 300L : Math.min(30L, 5L * Math.min(attempt, 6));
        eventLogger.warn("rebalance.private-stream.reconnect.scheduled", Map.of(
                "attempt", attempt,
                "delaySeconds", delaySeconds,
                "mode", slowRetry ? "slow" : "fast"
        ));
        reconnectFuture = scheduler.schedule(() -> {
            try {
                privateStreamGateway.close();
            } catch (Exception ignored) {
            }
            if (!shutdown.get()) {
                privateStreamGateway.connect(this, this, this, this);
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    private void checkPrivateStreamFreshness() {
        if (!running.get() || shutdown.get() || !privateStreamConnected.get()) {
            return;
        }
        if (workingOrderRegistry.snapshot().stream().noneMatch(order ->
                order != null && RebalanceService.isRebalanceClientOrder(order.clientOrderId()))) {
            return;
        }
        Instant lastMessageAt = lastPrivateStreamMessageAt.get();
        long staleSeconds = Duration.between(lastMessageAt, Instant.now()).toSeconds();
        long thresholdSeconds = Math.max(600L, pollInterval.toSeconds() * 20L);
        if (staleSeconds < thresholdSeconds) {
            return;
        }
        privateStreamConnected.set(false);
        eventLogger.warn("rebalance.private-stream.stale", Map.of(
                "lastMessageAt", lastMessageAt.toString(),
                "staleSeconds", staleSeconds,
                "thresholdSeconds", thresholdSeconds
        ));
        alertService.warning("REBALANCE_PRIVATE_STREAM_STALE", "Rebalance private stream stale; reconnect scheduled", Map.of(
                "staleSeconds", staleSeconds,
                "thresholdSeconds", thresholdSeconds
        ));
        scheduleReconnect();
    }

    private boolean handleFundingFee(FundingFeeEvent fundingFeeEvent, String source) {
        if (fundingFeeEvent == null || fundingFeeEvent.symbol() == null || !fundingFeeEvent.symbol().equalsIgnoreCase(symbol)) {
            return false;
        }
        if (fundingFeeEvent.executionId() != null
                && !fundingFeeEvent.executionId().isBlank()
                && !processedFundingFeeIds.add(fundingFeeEvent.executionId())) {
            return false;
        }
        eventLogger.info("rebalance.funding-fee.received", Map.of(
                "source", source,
                "executionId", fundingFeeEvent.executionId() == null ? "" : fundingFeeEvent.executionId(),
                "symbol", fundingFeeEvent.symbol(),
                "time", fundingFeeEvent.time() == null ? "" : fundingFeeEvent.time(),
                "fee", fundingFeeEvent.fee() == null ? "" : fundingFeeEvent.fee(),
                "feeCurrency", fundingFeeEvent.feeCurrency() == null ? "" : fundingFeeEvent.feeCurrency()
        ));
        fundingFeeObserver.accept(fundingFeeEvent);
        return true;
    }

    private boolean reconcileMissingExecutions() {
        if (orderQueryGateway == null || Instant.now().isBefore(executionHistoryRetryAt)) {
            return false;
        }
        Set<String> clientOrderIds = workingOrderRegistry.snapshot().stream()
                .map(WorkingOrder::clientOrderId)
                .filter(RebalanceService::isRebalanceClientOrder)
                .filter(id -> !reconciledTerminalOrders.contains(id) || terminalRefreshes.containsKey(id))
                .collect(Collectors.toSet());
        if (clientOrderIds.isEmpty()) {
            return false;
        }
        boolean reconciled = false;
        try {
            Instant end = Instant.now();
            for (FillEvent fillEvent : fetchExecutionHistory(clientOrderIds, end.minus(EXECUTION_HISTORY_LOOKBACK), end)) {
                reconciled = handleExecution(fillEvent, "rebalance-rest-reconcile") || reconciled;
            }
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.execution.reconcile.failed", Map.of("at", Instant.now(), "message", e.getMessage()));
            alertService.warning("REBALANCE_EXECUTION_RECONCILE_FAILED", "Rebalance execution reconciliation failed", Map.of("message", e.getMessage()));
        }
        return reconciled;
    }

    private List<FillEvent> fetchExecutionHistory(Set<String> clientOrderIds, Instant start, Instant end) {
        try {
            List<FillEvent> executions = orderQueryGateway.fetchExecutionsForOrders(symbol, clientOrderIds, start, end);
            executionBackoffSeconds = 0;
            executionHistoryRetryAt = Instant.EPOCH;
            return executions;
        } catch (BybitRateLimitException e) {
            executionBackoffSeconds = Math.min(MAX_EXECUTION_BACKOFF_SECONDS, Math.max(2, executionBackoffSeconds * 2));
            executionHistoryRetryAt = Instant.now().plusSeconds(executionBackoffSeconds);
            eventLogger.warn("rebalance.execution-history.rate-limited", Map.of(
                    "retryAt", executionHistoryRetryAt,
                    "delaySeconds", executionBackoffSeconds,
                    "clientOrderCount", clientOrderIds.size()
            ));
            throw e;
        }
    }

    private boolean reconcileFundingFees() {
        if (fundingFeeQueryGateway == null) {
            return false;
        }
        Instant cycleStart = rebalanceService.activeCycleStartedAt();
        Instant start = fundingFeeReconcileStart.get();
        if (start == null || (cycleStart != null && cycleStart.isAfter(start))) {
            start = cycleStart;
        }
        if (start == null) {
            return false;
        }
        boolean reconciled = false;
        Instant now = Instant.now();
        try {
            for (FundingFeeQueryWindow window : fundingFeeQueryWindows(start, now)) {
                for (FundingFeeEvent fundingFeeEvent : fundingFeeQueryGateway.fetchFundingFees(
                        symbol,
                        window.startInclusive(),
                        window.endInclusive()
                )) {
                    reconciled = handleFundingFee(fundingFeeEvent, "rebalance-rest-reconcile") || reconciled;
                }
            }
            fundingFeeReconcileStart.set(now.minus(FUNDING_FEE_RECONCILE_OVERLAP));
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.funding-fee.reconcile.failed", Map.of("at", Instant.now(), "message", e.getMessage()));
            alertService.warning("REBALANCE_FUNDING_FEE_RECONCILE_FAILED", "Rebalance funding fee reconciliation failed", Map.of("message", e.getMessage()));
        }
        return reconciled;
    }

    static List<FundingFeeQueryWindow> fundingFeeQueryWindows(Instant startInclusive, Instant endInclusive) {
        if (startInclusive == null || endInclusive == null || startInclusive.isAfter(endInclusive)) {
            return List.of();
        }
        List<FundingFeeQueryWindow> windows = new java.util.ArrayList<>();
        Instant windowStart = startInclusive;
        while (!windowStart.isAfter(endInclusive)) {
            Instant windowEnd = windowStart.plus(FUNDING_FEE_QUERY_WINDOW);
            if (windowEnd.isAfter(endInclusive)) {
                windowEnd = endInclusive;
            }
            windows.add(new FundingFeeQueryWindow(windowStart, windowEnd));
            if (windowEnd.equals(endInclusive)) {
                break;
            }
            windowStart = windowEnd.plusMillis(1);
        }
        return List.copyOf(windows);
    }

    record FundingFeeQueryWindow(Instant startInclusive, Instant endInclusive) {
    }

    private OpenOrderReconciliation reconcileOpenOrders() {
        if (orderQueryGateway == null) {
            return OpenOrderReconciliation.none();
        }
        try {
            List<WorkingOrder> remoteOpenOrders = orderQueryGateway.fetchOpenOrders(symbol).stream()
                    .filter(order -> order != null && order.symbol() != null && order.symbol().equalsIgnoreCase(symbol))
                    .filter(order -> RebalanceService.isRebalanceClientOrder(order.clientOrderId()))
                    .filter(RebalanceLiveRunner::isActiveOrder)
                    .toList();
            Set<String> remoteOpenClientOrderIds = remoteOpenOrders.stream()
                    .map(WorkingOrder::clientOrderId)
                    .collect(Collectors.toSet());
            remoteOpenClientOrderIds.forEach(missingOpenOrderObservations::remove);
            remoteOpenOrders.forEach(workingOrderRegistry::trackRemote);

            Instant visibilityCutoff = Instant.now().minus(OPEN_ORDER_VISIBILITY_GRACE);
            List<WorkingOrder> locallyOpenButMissingRemote = workingOrderRegistry.snapshot().stream()
                    .filter(RebalanceLiveRunner::isActiveOrder)
                    .filter(order -> order.symbol() != null && order.symbol().equalsIgnoreCase(symbol))
                    .filter(order -> RebalanceService.isRebalanceClientOrder(order.clientOrderId()))
                    .filter(order -> !remoteOpenClientOrderIds.contains(order.clientOrderId()))
                    .filter(order -> order.createdAt() == null || !order.createdAt().isAfter(visibilityCutoff))
                    .toList();
            if (locallyOpenButMissingRemote.isEmpty() || Instant.now().isBefore(executionHistoryRetryAt)) {
                return OpenOrderReconciliation.none();
            }
            Set<String> missingOrderIds = locallyOpenButMissingRemote.stream()
                    .map(WorkingOrder::clientOrderId)
                    .collect(Collectors.toSet());
            Instant end = Instant.now();
            List<FillEvent> missingOrderExecutions = fetchExecutionHistory(
                    missingOrderIds, end.minus(EXECUTION_HISTORY_LOOKBACK), end);
            Set<String> clientOrderIdsWithExecutions = missingOrderExecutions.stream()
                    .map(FillEvent::clientOrderId)
                    .collect(Collectors.toSet());
            boolean recoveredExecution = false;
            for (FillEvent fillEvent : missingOrderExecutions) {
                recoveredExecution = handleExecution(fillEvent, "rebalance-rest-reconcile-missing-open") || recoveredExecution;
            }
            if (!clientOrderIdsWithExecutions.isEmpty()) {
                clientOrderIdsWithExecutions.forEach(missingOpenOrderObservations::remove);
                eventLogger.warn("rebalance.open-orders.missing.execution-found", Map.of(
                        "symbol", symbol,
                        "executionCount", missingOrderExecutions.size(),
                        "clientOrderIds", clientOrderIdsWithExecutions
                ));
            }
            List<WorkingOrder> missingWithoutExecutions = locallyOpenButMissingRemote.stream()
                    .filter(order -> !clientOrderIdsWithExecutions.contains(order.clientOrderId()))
                    .toList();
            if (missingWithoutExecutions.isEmpty()) {
                return new OpenOrderReconciliation(false, true);
            }
            Set<String> missingClientOrderIds = missingWithoutExecutions.stream()
                    .map(WorkingOrder::clientOrderId)
                    .collect(Collectors.toSet());
            List<WorkingOrder> terminalOrders = orderQueryGateway.fetchRecentOrders(symbol, missingClientOrderIds).stream()
                    .filter(order -> order.status() == OrderStatus.CANCELED || order.status() == OrderStatus.EXPIRED)
                    .filter(order -> order.cumulativeExecutedQty() != null && order.cumulativeExecutedQty().signum() == 0)
                    .toList();
            List<WorkingOrder> awaitingConfirmation = missingWithoutExecutions.stream()
                    .filter(order -> terminalOrders.stream().noneMatch(terminal -> terminal.clientOrderId().equals(order.clientOrderId())))
                    .toList();
            if (!awaitingConfirmation.isEmpty()) {
                awaitingConfirmation.forEach(order -> missingOpenOrderObservations.merge(order.clientOrderId(), 1, Integer::sum));
                eventLogger.warn("rebalance.open-orders.missing.pending", Map.of(
                        "symbol", symbol,
                        "remoteOpenCount", remoteOpenOrders.size(),
                        "clientOrderIds", awaitingConfirmation.stream().map(WorkingOrder::clientOrderId).toList(),
                        "reason", "terminal-order-status-not-confirmed"
                ));
            }
            if (terminalOrders.isEmpty()) {
                return OpenOrderReconciliation.none();
            }
            Instant now = Instant.now();
            terminalOrders.forEach(order -> {
                workingOrderRegistry.markCanceled(order.clientOrderId(), now);
                rebalanceService.onOrderUpdate(order.symbol(), order.clientOrderId(), order.status(), order.updatedAt());
                missingOpenOrderObservations.remove(order.clientOrderId());
            });
            eventLogger.warn("rebalance.open-orders.reconciled", Map.of(
                    "symbol", symbol,
                    "remoteOpenCount", remoteOpenOrders.size(),
                    "locallyCanceledCount", terminalOrders.size(),
                    "clientOrderIds", terminalOrders.stream().map(WorkingOrder::clientOrderId).toList()
            ));
            alertService.warning("REBALANCE_OPEN_ORDERS_RECONCILED", "Rebalance local open orders were missing remotely and marked canceled", Map.of(
                    "symbol", symbol,
                    "remoteOpenCount", remoteOpenOrders.size(),
                    "locallyCanceledCount", terminalOrders.size()
            ));
            return new OpenOrderReconciliation(true, recoveredExecution);
        } catch (RuntimeException e) {
            eventLogger.error("rebalance.open-orders.reconcile.failed", Map.of("at", Instant.now(), "message", e.getMessage()));
            alertService.warning("REBALANCE_OPEN_ORDERS_RECONCILE_FAILED", "Rebalance open order reconciliation failed", Map.of("message", e.getMessage()));
            return OpenOrderReconciliation.none();
        }
    }

    private static boolean isActiveOrder(WorkingOrder order) {
        return order != null && order.status() == OrderStatus.NEW;
    }

    private record OpenOrderReconciliation(boolean orderStateChanged, boolean recoveredExecution) {
        private static OpenOrderReconciliation none() {
            return new OpenOrderReconciliation(false, false);
        }
    }
}
