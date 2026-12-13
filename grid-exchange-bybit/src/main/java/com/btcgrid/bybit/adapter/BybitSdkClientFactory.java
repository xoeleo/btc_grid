package com.btcgrid.bybit.adapter;

import com.bybit.api.client.config.BybitApiConfig;
import com.bybit.api.client.domain.trade.request.TradeOrderRequest;
import com.bybit.api.client.restApi.BybitApiAccountRestClient;
import com.bybit.api.client.restApi.BybitApiAssetRestClient;
import com.bybit.api.client.restApi.BybitApiMarketRestClient;
import com.bybit.api.client.restApi.BybitApiPositionRestClient;
import com.bybit.api.client.restApi.BybitApiTradeRestClient;
import com.bybit.api.client.service.BybitApiClientFactory;
import com.bybit.api.client.service.BybitApiServiceGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import retrofit2.Call;
import retrofit2.http.GET;
import retrofit2.http.Headers;
import retrofit2.http.Query;

public class BybitSdkClientFactory {

    private static final String DEMO_REST_DOMAIN = "https://api-demo.bybit.com";
    private static final Duration ORDER_HISTORY_COOLDOWN = Duration.ofSeconds(10);

    private final BybitSdkConfig config;
    private final Clock clock;
    private final BybitApiClientFactory marketDelegate;
    private final BybitApiClientFactory tradeDelegate;
    private final String tradeBaseUrl;
    private final BybitKlineCache klineCache;
    private final OrderHistoryApi orderHistoryApi;
    private final AtomicReference<Instant> orderHistoryRetryAt = new AtomicReference<>(Instant.MIN);

    public BybitSdkClientFactory(BybitSdkConfig config) {
        this(config, Clock.systemUTC());
    }

    BybitSdkClientFactory(BybitSdkConfig config, Clock clock) {
        this.config = config;
        this.clock = clock;
        this.klineCache = new BybitKlineCache(clock);
        this.tradeBaseUrl = config.demo()
                ? DEMO_REST_DOMAIN
                : (config.testnet() ? BybitApiConfig.TESTNET_DOMAIN : BybitApiConfig.MAINNET_DOMAIN);
        String marketBaseUrl = !config.demo() && config.publicMarketMainnet() ? BybitApiConfig.MAINNET_DOMAIN : this.tradeBaseUrl;
        this.tradeDelegate = BybitApiClientFactory.newInstance(
                config.apiKey(),
                config.apiSecret(),
                this.tradeBaseUrl,
                config.recvWindow()
        );
        this.marketDelegate = BybitApiClientFactory.newInstance(
                marketBaseUrl,
                config.debugMode()
        );
        this.orderHistoryApi = BybitApiServiceGenerator.createService(
                OrderHistoryApi.class, config.apiKey(), config.apiSecret(), tradeBaseUrl,
                false, config.recvWindow(), "", ""
        );
    }

    public BybitApiMarketRestClient createMarketRestClient() {
        return marketDelegate.newMarketDataRestClient();
    }

    BybitKlineCache klineCache() {
        return klineCache;
    }

    public BybitApiTradeRestClient createTradeRestClient() {
        return tradeDelegate.newTradeRestClient();
    }

    Object fetchFilteredOrderHistory(TradeOrderRequest request, String statuses) {
        return BybitApiServiceGenerator.executeSync(orderHistoryApi.getOrderHistory(
                request.getCategory().getCategoryTypeId(), request.getSymbol(), request.getOrderLinkId(),
                statuses, request.getLimit(), request.getCursor()
        ));
    }

    <T> T queryOrderHistory(Supplier<T> query) {
        Instant retryAt = orderHistoryRetryAt.get();
        if (clock.instant().isBefore(retryAt)) {
            throw new BybitRateLimitException("Bybit order history cooling down until " + retryAt);
        }
        try {
            return query.get();
        } catch (BybitRateLimitException e) {
            Instant next = clock.instant().plus(ORDER_HISTORY_COOLDOWN);
            orderHistoryRetryAt.accumulateAndGet(next, (previous, candidate) -> previous.isAfter(candidate) ? previous : candidate);
            throw e;
        }
    }

    // SDK 1.4.0 models orderStatus as a single enum. Bybit accepts a comma-separated string.
    interface OrderHistoryApi {
        @Headers("X-BAPI-SIGN-TYPE: 2")
        @GET("/v5/order/history")
        Call<Object> getOrderHistory(
                @Query("category") String category,
                @Query("symbol") String symbol,
                @Query("orderLinkId") String orderLinkId,
                @Query("orderStatus") String statuses,
                @Query("limit") Integer limit,
                @Query("cursor") String cursor
        );
    }

    public BybitApiAccountRestClient createAccountRestClient() {
        return tradeDelegate.newAccountRestClient();
    }

    public BybitApiAssetRestClient createAssetRestClient() {
        return tradeDelegate.newAssetRestClient();
    }

    public BybitApiPositionRestClient createPositionRestClient() {
        return tradeDelegate.newPositionRestClient();
    }

    public BybitSdkConfig config() {
        return config;
    }

    public String tradeBaseUrl() {
        return tradeBaseUrl;
    }
}
