package com.btcgrid.bybit.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bybit.api.client.domain.trade.request.TradeOrderRequest;
import com.bybit.api.client.restApi.BybitApiTradeRestClient;
import com.bybit.api.client.service.BybitApiServiceGenerator;
import com.btcgrid.common.model.FillEvent;
import com.btcgrid.common.model.OrderStatus;
import com.btcgrid.common.model.ProductCategory;
import com.btcgrid.common.model.WorkingOrder;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BybitSdkOrderQueryGatewayTest {

    @Test
    void paginatesOpenOrdersAndPassesCursor() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getOpenOrders", List.of(
                response(List.of(order("open-1")), "page-2"),
                response(List.of(order("open-2")), "")
        ));

        List<WorkingOrder> orders = gateway(fake).fetchOpenOrders("SOLUSDT");

        assertEquals(List.of("open-1", "open-2"), orders.stream().map(WorkingOrder::clientOrderId).toList());
        assertEquals(2, fake.cursors("getOpenOrders").size());
        assertEquals(null, fake.cursors("getOpenOrders").get(0));
        assertEquals("page-2", fake.cursors("getOpenOrders").get(1));
    }

    @Test
    void targetedExecutionHistoryPaginatesAndDeduplicatesExecutionIds() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getTradeHistory", List.of(
                response(List.of(fill("exec-1", "GRID-1", 1_000L)), "page-2"),
                response(List.of(fill("exec-1", "GRID-1", 1_000L), fill("exec-2", "GRID-1", 2_000L)), "")
        ));
        Instant end = Instant.now();

        List<FillEvent> fills = gateway(fake).fetchExecutions(
                "SOLUSDT", Set.of("GRID-1"), end.minusSeconds(60), end
        );

        assertEquals(List.of("exec-1", "exec-2"), fills.stream().map(FillEvent::executionId).toList());
        assertEquals(List.of("GRID-1", "GRID-1"), fake.orderLinkIds("getTradeHistory"));
        assertEquals(2, fake.cursors("getTradeHistory").size());
        assertEquals(null, fake.cursors("getTradeHistory").get(0));
        assertEquals("page-2", fake.cursors("getTradeHistory").get(1));
    }

    @Test
    void manyTargetOrdersUseOneSymbolPaginationAndFilterUnrelatedExecutions() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getTradeHistory", List.of(
                response(List.of(fill("exec-2", "GRID-99", 2_000L), Map.of("orderLinkId", "OTHER")), "page-2"),
                response(List.of(fill("exec-1", "GRID-0", 1_000L)), "")
        ));
        Set<String> targets = java.util.stream.IntStream.range(0, 100).mapToObj(index -> "GRID-" + index)
                .collect(java.util.stream.Collectors.toSet());
        Instant end = Instant.now();

        List<FillEvent> fills = gateway(fake).fetchExecutionsForOrders("SOLUSDT", targets, end.minusSeconds(60), end);

        assertEquals(List.of("exec-1", "exec-2"), fills.stream().map(FillEvent::executionId).toList());
        assertEquals(2, fake.orderLinkIds("getTradeHistory").size());
        assertTrue(fake.orderLinkIds("getTradeHistory").stream().allMatch(Objects::isNull));
        assertEquals("page-2", fake.cursors("getTradeHistory").get(1));
    }

    @Test
    void rateLimitOnLaterExecutionPageFailsWithoutReturningPartialHistory() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getTradeHistory", List.of(
                response(List.of(fill("exec-1", "GRID-1", 1_000L)), "page-2"),
                Map.of("retCode", 10006, "retMsg", "Exceeded the API Rate Limit")
        ));
        Instant end = Instant.now();

        assertThrows(BybitRateLimitException.class, () -> gateway(fake).fetchExecutionsForOrders(
                "SOLUSDT", Set.of("GRID-1", "GRID-2", "GRID-3", "GRID-4", "GRID-5"), end.minusSeconds(60), end
        ));
        assertEquals(2, fake.orderLinkIds("getTradeHistory").size());
    }

    @Test
    void orderHistoryFindsTargetOnSecondPageAfterMoreThanFiftyRows() {
        FakeTradeClient fake = new FakeTradeClient();
        List<Map<String, Object>> firstPage = new ArrayList<>();
        for (int index = 0; index < 50; index++) {
            firstPage.add(order("OTHER-" + index));
        }
        fake.responses("getOrderHistory", List.of(
                response(firstPage, "page-2"),
                response(List.of(order("GRID-target")), "")
        ));

        List<WorkingOrder> orders = gateway(fake).fetchRecentOrders("SOLUSDT", Set.of("GRID-target"));

        assertEquals(List.of("GRID-target"), orders.stream().map(WorkingOrder::clientOrderId).toList());
        assertEquals(2, fake.cursors("getOrderHistory").size());
        assertEquals("page-2", fake.cursors("getOrderHistory").get(1));
    }

    @Test
    void orderHistoryFailureOnSecondPageDoesNotReturnFirstPage() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getOrderHistory", List.of(
                response(List.of(order("GRID-target")), "page-2"),
                Map.of("retCode", 10006, "retMsg", "request expired", "result", Map.of("list", List.of()))
        ));

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> gateway(fake).fetchRecentOrders("SOLUSDT", Set.of("GRID-target"))
        );

        assertTrue(error.getMessage().contains("retCode=10006"));
    }

    @Test
    void missingOrderUsesExplicitStatusFilterOnEveryPage() {
        for (String status : List.of("Cancelled", "Rejected", "Deactivated")) {
            FakeTradeClient fake = new FakeTradeClient();
            Map<String, Object> otherSymbol = order("GRID-target");
            otherSymbol.put("symbol", "BTCUSDT");
            Map<String, Object> terminal = order("GRID-target");
            terminal.put("orderStatus", status);
            fake.responses("getOrderHistory", List.of(response(List.of(otherSymbol), "")));
            fake.responses("filteredOrderHistory", List.of(
                    response(List.of(order("OTHER")), "page-2"),
                    response(List.of(terminal), "")
            ));

            List<WorkingOrder> orders = gateway(fake).fetchRecentOrders("SOLUSDT", Set.of("GRID-target"));

            assertEquals(1, orders.size());
            assertEquals(status.equals("Rejected") ? OrderStatus.EXPIRED : OrderStatus.CANCELED, orders.get(0).status());
            assertEquals(BigDecimal.ZERO, orders.get(0).cumulativeExecutedQty());
            assertEquals(List.of("GRID-target", "GRID-target"), fake.orderLinkIds("filteredOrderHistory"));
            assertEquals("page-2", fake.cursors("filteredOrderHistory").get(1));
            assertTrue(fake.requests.stream()
                    .filter(request -> request.method().equals("filteredOrderHistory"))
                    .allMatch(request -> "Cancelled,Rejected,Deactivated".equals(request.statuses())));
        }
    }

    @Test
    void partiallyFilledCancellationFromDefaultHistoryKeepsItsExecutionQuantity() {
        FakeTradeClient fake = new FakeTradeClient();
        Map<String, Object> terminal = order("GRID-partial");
        terminal.put("orderStatus", "PartiallyFilledCanceled");
        terminal.put("cumExecQty", "0.4");
        fake.responses("getOrderHistory", List.of(response(List.of(terminal), "")));

        WorkingOrder order = gateway(fake).fetchRecentOrders("SOLUSDT", Set.of("GRID-partial")).get(0);

        assertEquals(OrderStatus.CANCELED, order.status());
        assertEquals(new BigDecimal("0.4"), order.cumulativeExecutedQty());
        assertEquals(1, fake.requests.size());
    }

    @Test
    void missingOrderStaysUnconfirmedAfterFilteredHistory() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getOrderHistory", List.of(response(List.of(), "")));
        fake.responses("filteredOrderHistory", List.of(response(List.of(order("OTHER")), "")));

        assertTrue(gateway(fake).fetchRecentOrders("SOLUSDT", Set.of("GRID-missing")).isEmpty());
        assertEquals(List.of("GRID-missing"), fake.orderLinkIds("filteredOrderHistory"));
    }

    @Test
    void filteredHistoryFailureDoesNotReturnEarlierEvidence() {
        FakeTradeClient fake = new FakeTradeClient();
        Map<String, Object> terminal = order("GRID-target");
        terminal.put("orderStatus", "Cancelled");
        fake.responses("getOrderHistory", List.of(response(List.of(), "")));
        fake.responses("filteredOrderHistory", List.of(
                response(List.of(terminal), "page-2"),
                Map.of("retCode", 10006, "retMsg", "Exceeded the API Rate Limit")
        ));

        BybitSdkClientFactory factory = factory(fake);
        BybitSdkOrderQueryGateway first = new BybitSdkOrderQueryGateway(factory, ProductCategory.SPOT);
        BybitSdkOrderQueryGateway second = new BybitSdkOrderQueryGateway(factory, ProductCategory.LINEAR);
        assertThrows(BybitRateLimitException.class,
                () -> first.fetchRecentOrders("SOLUSDT", Set.of("GRID-target")));
        int requestsBeforeRetry = fake.requests.size();
        BybitRateLimitException cooldown = assertThrows(BybitRateLimitException.class,
                () -> second.fetchRecentOrders("BTCUSDT", Set.of("RBAL-target")));
        assertTrue(cooldown.getMessage().contains("cooling down"));
        assertEquals(requestsBeforeRetry, fake.requests.size());
    }

    @Test
    void filteredHistorySendsCommaSeparatedStatusQueryWithSigningEnabled() {
        BybitSdkClientFactory.OrderHistoryApi api = BybitApiServiceGenerator.createService(
                BybitSdkClientFactory.OrderHistoryApi.class, "https://example.invalid", false, 5_000L, ""
        );
        var request = api.getOrderHistory("spot", "SOLUSDT", "GRID-target",
                "Cancelled,Rejected,Deactivated", 50, "next").request();

        assertEquals("2", request.header("X-BAPI-SIGN-TYPE"));
        assertEquals("/v5/order/history", request.url().encodedPath());
        assertEquals("Cancelled,Rejected,Deactivated", request.url().queryParameter("orderStatus"));
        assertEquals("GRID-target", request.url().queryParameter("orderLinkId"));
        assertEquals("next", request.url().queryParameter("cursor"));
    }

    @Test
    void terminalOrderWithoutCumulativeExecutedQtyFailsClosed() {
        FakeTradeClient fake = new FakeTradeClient();
        Map<String, Object> terminal = new LinkedHashMap<>(order("GRID-filled"));
        terminal.put("orderStatus", "Filled");
        terminal.remove("cumExecQty");
        fake.responses("getOrderHistory", List.of(response(List.of(terminal), "")));

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> gateway(fake).fetchRecentOrders("SOLUSDT", Set.of("GRID-filled"))
        );

        assertTrue(error.getMessage().contains("cumExecQty"));
    }

    @Test
    void missingRetCodeFailsClosed() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getOpenOrders", List.of(Map.of(
                "retMsg", "missing code",
                "result", Map.of("list", List.of())
        )));

        assertThrows(IllegalStateException.class, () -> gateway(fake).fetchOpenOrders("SOLUSDT"));
    }

    @Test
    void paginationApiErrorFailsInsteadOfReturningEarlierPages() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getOpenOrders", List.of(
                response(List.of(order("open-1")), "page-2"),
                Map.of("retCode", 10001, "retMsg", "permission denied", "result", Map.of("list", List.of()))
        ));

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> gateway(fake).fetchOpenOrders("SOLUSDT")
        );

        assertTrue(error.getMessage().contains("retCode=10001"));
    }

    @Test
    void repeatedCursorFailsClosed() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getOpenOrders", List.of(
                response(List.of(order("open-1")), "same"),
                response(List.of(order("open-2")), "same")
        ));

        assertThrows(IllegalStateException.class, () -> gateway(fake).fetchOpenOrders("SOLUSDT"));
    }

    @Test
    void executionRangeOlderThanConservativeSevenDayWindowIsRejected() {
        Instant end = Instant.now().minusSeconds(8 * 24 * 60 * 60L);
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> gateway(new FakeTradeClient()).fetchExecutions(
                        "SOLUSDT", Set.of("GRID-1"), end.minusSeconds(1), end
                )
        );

        assertTrue(error.getMessage().contains("seven-day"));
    }

    @Test
    void recentExecutionQueryUsesTheFullSevenDayWindowWithoutSelfRejecting() {
        FakeTradeClient fake = new FakeTradeClient();
        fake.responses("getTradeHistory", List.of(response(List.of(), "")));

        assertTrue(gateway(fake).fetchRecentExecutions("SOLUSDT", Set.of("GRID-1")).isEmpty());
    }

    @Test
    void emptyTargetSetDoesNotBroadenIntoWholeSymbolQuery() {
        FakeTradeClient fake = new FakeTradeClient();
        Instant end = Instant.now();

        assertTrue(gateway(fake).fetchExecutions(
                "SOLUSDT", Set.of(), end.minusSeconds(60), end
        ).isEmpty());
        assertTrue(fake.requests.isEmpty());
    }

    @Test
    void missingExecutionFieldsFailClosed() {
        for (String field : List.of("execId", "execQty", "execPrice", "execTime", "execValue", "execFee")) {
            FakeTradeClient fake = new FakeTradeClient();
            Map<String, Object> malformed = new LinkedHashMap<>(fill("exec-missing", "GRID-1", 1_000L));
            malformed.remove(field);
            fake.responses("getTradeHistory", List.of(response(List.of(malformed), "")));
            Instant end = Instant.now();

            IllegalStateException error = assertThrows(
                    IllegalStateException.class,
                    () -> gateway(fake).fetchExecutions("SOLUSDT", Set.of("GRID-1"), end.minusSeconds(60), end)
            );

            assertTrue(error.getMessage().contains(field), "missing field: " + field);
        }
    }

    @Test
    void contradictoryDuplicateExecutionIdFailsClosed() {
        FakeTradeClient fake = new FakeTradeClient();
        Map<String, Object> contradictory = new LinkedHashMap<>(fill("exec-duplicate", "GRID-1", 1_000L));
        contradictory.put("execQty", "2");
        fake.responses("getTradeHistory", List.of(
                response(List.of(fill("exec-duplicate", "GRID-1", 1_000L)), "page-2"),
                response(List.of(contradictory), "")
        ));
        Instant end = Instant.now();

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> gateway(fake).fetchExecutions("SOLUSDT", Set.of("GRID-1"), end.minusSeconds(60), end)
        );

        assertTrue(error.getMessage().contains("exec-duplicate"));
    }

    private BybitSdkOrderQueryGateway gateway(FakeTradeClient fake) {
        return new BybitSdkOrderQueryGateway(factory(fake), ProductCategory.SPOT);
    }

    private BybitSdkClientFactory factory(FakeTradeClient fake) {
        return new BybitSdkClientFactory(
                new BybitSdkConfig("", "", false, false, false, false, 5_000L)
        ) {
            @Override
            public BybitApiTradeRestClient createTradeRestClient() {
                return fake.client;
            }

            @Override
            Object fetchFilteredOrderHistory(TradeOrderRequest request, String statuses) {
                return fake.respond("filteredOrderHistory", request, statuses);
            }
        };
    }

    private static Map<String, Object> response(List<Map<String, Object>> rows, String cursor) {
        return Map.of(
                "retCode", 0,
                "retMsg", "OK",
                "result", Map.of("list", rows, "nextPageCursor", cursor)
        );
    }

    private static Map<String, Object> order(String id) {
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("symbol", "SOLUSDT");
        order.put("orderLinkId", id);
        order.put("orderId", "exchange-" + id);
        order.put("side", "Buy");
        order.put("orderType", "Limit");
        order.put("price", "80");
        order.put("qty", "1");
        order.put("orderStatus", "New");
        order.put("cumExecQty", "0");
        order.put("createdTime", "1000");
        order.put("updatedTime", "1000");
        return order;
    }

    private static Map<String, Object> fill(String executionId, String clientOrderId, long time) {
        return Map.of(
                "symbol", "SOLUSDT",
                "execId", executionId,
                "orderLinkId", clientOrderId,
                "side", "Buy",
                "execQty", "1",
                "execPrice", "80",
                "execTime", Long.toString(time),
                "execValue", "80",
                "execFee", "0.01",
                "feeCurrency", "USDT"
        );
    }

    private static final class FakeTradeClient {
        private final Map<String, List<Object>> responsesByMethod = new LinkedHashMap<>();
        private final List<RequestRecord> requests = new ArrayList<>();
        private final Map<String, Integer> responseIndexes = new LinkedHashMap<>();
        private final BybitApiTradeRestClient client = (BybitApiTradeRestClient) Proxy.newProxyInstance(
                BybitApiTradeRestClient.class.getClassLoader(),
                new Class<?>[]{BybitApiTradeRestClient.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (!name.equals("getOpenOrders") && !name.equals("getOrderHistory") && !name.equals("getTradeHistory")) {
                        return null;
                    }
                    return respond(name, (TradeOrderRequest) args[0], null);
                }
        );

        private void responses(String method, List<?> responses) {
            responseIndexes.put(method, 0);
            responsesByMethod.put(method, new ArrayList<>(responses));
        }

        private Object respond(String method, TradeOrderRequest request, String statuses) {
            requests.add(new RequestRecord(method, request.getCursor(), request.getOrderLinkId(), statuses));
            int index = responseIndexes.getOrDefault(method, 0);
            List<Object> responses = responsesByMethod.getOrDefault(method, List.of());
            if (index >= responses.size()) {
                throw new AssertionError("no fake response for " + method + " call " + index);
            }
            responseIndexes.put(method, index + 1);
            return responses.get(index);
        }

        private List<String> cursors(String method) {
            return requests.stream().filter(request -> request.method().equals(method)).map(RequestRecord::cursor).toList();
        }

        private List<String> orderLinkIds(String method) {
            return requests.stream().filter(request -> request.method().equals(method)).map(RequestRecord::orderLinkId).toList();
        }
    }

    private record RequestRecord(String method, String cursor, String orderLinkId, String statuses) {
    }
}
