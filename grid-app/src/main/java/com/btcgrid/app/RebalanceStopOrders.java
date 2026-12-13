package com.btcgrid.app;

import com.btcgrid.bybit.adapter.BybitOrderQueryGateway;
import com.btcgrid.bybit.adapter.BybitTradeGateway;
import com.btcgrid.common.model.FillEvent;
import com.btcgrid.common.model.OrderStatus;
import com.btcgrid.common.model.WorkingOrder;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

final class RebalanceStopOrders {
    private static final int CONFIRM_ATTEMPTS = 5;

    private RebalanceStopOrders() {}

    static void reconcile(String symbol, Instant lastRecorded, WorkingOrderRegistry registry,
            BybitOrderQueryGateway query, BybitTradeGateway trade, Consumer<FillEvent> recordFill) {
        Map<String, WorkingOrder> pending = new LinkedHashMap<>();
        registry.snapshot().stream().filter(order -> owned(symbol, order) && order.status() == OrderStatus.NEW)
                .forEach(order -> pending.put(order.clientOrderId(), order));
        for (WorkingOrder order : query.fetchOpenOrders(symbol)) {
            if (!owned(symbol, order) || order.status() != OrderStatus.NEW) continue;
            pending.put(order.clientOrderId(), order);
            registry.trackRemote(order);
            try {
                trade.cancel(symbol, order.clientOrderId());
                registry.markCancelPending(order.clientOrderId(), Instant.now());
            } catch (RuntimeException ignored) {
                // A fill may win the cancel race. The terminal query below is authoritative.
            }
        }
        Instant since = pending.values().stream().map(WorkingOrder::createdAt)
                .filter(at -> at != null).min(Instant::compareTo)
                .filter(at -> lastRecorded == null || at.isBefore(lastRecorded)).orElse(lastRecorded);
        for (int attempt = 0; attempt < CONFIRM_ATTEMPTS; attempt++) {
            if (attempt > 0) waitForExchange();
            if (query.fetchOpenOrders(symbol).stream().anyMatch(order -> owned(symbol, order))) continue;
            Map<String, WorkingOrder> terminal = new LinkedHashMap<>();
            if (!pending.isEmpty()) {
                for (WorkingOrder order : query.fetchRecentOrders(symbol, pending.keySet())) {
                    if (owned(symbol, order) && pending.containsKey(order.clientOrderId())
                            && order.status() != OrderStatus.NEW && order.cumulativeExecutedQty() != null) {
                        terminal.put(order.clientOrderId(), order);
                    }
                }
                if (terminal.size() != pending.size()) continue;
            }
            if (since != null) {
                Instant now = Instant.now();
                Instant start = since.minusMillis(1);
                if (start.isBefore(now.minus(Duration.ofDays(7)))) {
                    // The exchange's bounded history cannot certify the entire stop window.
                    throw new IllegalStateException("停机成交核对超出交易所七天窗口");
                }
                List<FillEvent> fills = query.fetchExecutions(symbol, null, start, now).stream()
                        .filter(fill -> symbol.equalsIgnoreCase(fill.symbol())
                                && RebalanceService.isRebalanceClientOrder(fill.clientOrderId()))
                        .sorted(Comparator.comparing(FillEvent::fillTime)).toList();
                if (!complete(terminal, fills)) continue;
                fills.forEach(recordFill);
            }
            terminal.values().forEach(registry::trackRemote);
            return;
        }
        throw new IllegalStateException("交易所挂单或成交终态未确认，请重试停止");
    }

    private static boolean complete(Map<String, WorkingOrder> terminal, List<FillEvent> fills) {
        Map<String, BigDecimal> filled = new LinkedHashMap<>();
        for (FillEvent fill : fills) filled.merge(fill.clientOrderId(), fill.fillQty(), BigDecimal::add);
        return terminal.values().stream().allMatch(order ->
                filled.getOrDefault(order.clientOrderId(), BigDecimal.ZERO).compareTo(order.cumulativeExecutedQty()) == 0);
    }

    private static boolean owned(String symbol, WorkingOrder order) {
        return order != null && symbol.equalsIgnoreCase(order.symbol())
                && RebalanceService.isRebalanceClientOrder(order.clientOrderId());
    }

    private static void waitForExchange() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("撤单核对已中断", e);
        }
    }
}
