package com.btcgrid.app;

import com.btcgrid.bybit.adapter.BybitOrderQueryGateway;
import com.btcgrid.bybit.adapter.BybitOrderSubmission;
import com.btcgrid.bybit.adapter.BybitTradeGateway;
import com.btcgrid.common.model.FillEvent;
import com.btcgrid.common.model.OrderIntent;
import com.btcgrid.common.model.OrderStatus;
import com.btcgrid.common.model.OrderType;
import com.btcgrid.common.model.TradeSide;
import com.btcgrid.common.model.WorkingOrder;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RebalanceStopOrdersTest {
    @Test
    void cancelsOnlyRebalanceOrdersAndRecordsTheFillThatBeatCancellation() {
        String symbol = "BTCUSDT";
        String id = "RBAL_BTCUSDT_PB_stop";
        Instant created = Instant.now().minusSeconds(2);
        BigDecimal qty = new BigDecimal("0.006");
        BigDecimal price = new BigDecimal("51155");
        WorkingOrder open = new WorkingOrder(symbol, id, "exchange", TradeSide.BUY, OrderType.LIMIT,
                price, qty, false, OrderStatus.NEW, created, created, null, BigDecimal.ZERO);
        WorkingOrder filled = new WorkingOrder(symbol, id, "exchange", TradeSide.BUY, OrderType.LIMIT,
                price, qty, false, OrderStatus.FILLED, created, Instant.now(), null, qty);
        WorkingOrder other = new WorkingOrder(symbol, "GRID_other", "other", TradeSide.SELL, OrderType.LIMIT,
                price, qty, false, OrderStatus.NEW, created, created);
        FillEvent execution = new FillEvent("late-fill", symbol, id, TradeSide.BUY, qty, price, Instant.now());
        List<String> cancels = new ArrayList<>();
        List<FillEvent> recorded = new ArrayList<>();
        BybitOrderQueryGateway query = new BybitOrderQueryGateway() {
            @Override public List<WorkingOrder> fetchOpenOrders(String s) {
                return cancels.isEmpty() ? List.of(open, other) : List.of(other);
            }
            @Override public List<WorkingOrder> fetchRecentOrders(String s, Set<String> ids) {
                assertEquals(Set.of(id), ids);
                return List.of(filled);
            }
            @Override public List<FillEvent> fetchRecentExecutions(String s, Set<String> ids) {
                throw new AssertionError("A complete bounded history is required");
            }
            @Override public List<FillEvent> fetchExecutions(String s, Set<String> ids, Instant start, Instant end) {
                assertFalse(start.isAfter(created));
                return List.of(execution, new FillEvent("other", symbol, other.clientOrderId(),
                        TradeSide.SELL, qty, price, execution.fillTime()));
            }
        };
        BybitTradeGateway trade = new BybitTradeGateway() {
            @Override public BybitOrderSubmission submit(OrderIntent order) {
                throw new AssertionError("Stopping must never submit an order");
            }
            @Override public void cancel(String s, String orderId) {
                cancels.add(orderId);
                throw new IllegalStateException("order already filled");
            }
        };
        WorkingOrderRegistry registry = new WorkingOrderRegistry();
        RebalanceStopOrders.reconcile(symbol, created, registry, query, trade, recorded::add);
        assertEquals(List.of(id), cancels);
        assertEquals(List.of(execution), recorded);
        WorkingOrder finished = registry.snapshot().iterator().next();
        assertEquals(OrderStatus.FILLED, finished.status());
        assertEquals(qty, finished.cumulativeExecutedQty());
    }
}
