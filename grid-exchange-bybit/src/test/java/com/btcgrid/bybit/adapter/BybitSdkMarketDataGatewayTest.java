package com.btcgrid.bybit.adapter;

import com.btcgrid.common.indicator.FourHourIndicatorCalculator;
import com.btcgrid.common.model.ProductCategory;
import com.bybit.api.client.domain.market.MarketInterval;
import com.bybit.api.client.domain.market.request.MarketDataRequest;
import com.bybit.api.client.restApi.BybitApiMarketRestClient;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BybitSdkMarketDataGatewayTest {
    @Test
    void concurrentGatewaysShareCandlesButEachReadsAFreshTicker() throws Exception {
        MutableClock clock = new MutableClock("2026-12-04T12:00:10Z");
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseRequest = new CountDownLatch(1);
        CountDownLatch bothTickers = new CountDownLatch(2);
        Fixture fixture = new Fixture(clock, interval -> {
            requestStarted.countDown();
            await(releaseRequest);
            return candles(0);
        }, bothTickers);

        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> fixture.gateway().latestSnapshot("BTCUSDT"));
            await(requestStarted);
            var second = pool.submit(() -> fixture.gateway().latestSnapshot("BTCUSDT"));
            await(bothTickers);
            releaseRequest.countDown();
            assertEquals(new BigDecimal("1"), first.get(5, TimeUnit.SECONDS).lastPrice());
            assertEquals(new BigDecimal("2"), second.get(5, TimeUnit.SECONDS).lastPrice());
            assertEquals(List.of(MarketInterval.FOUR_HOURLY), List.copyOf(fixture.klines));

            assertEquals(new BigDecimal("3"), fixture.gateway().latestQuote("BTCUSDT").lastPrice());
            clock.advance(Duration.ofSeconds(5));
            fixture.gateway().latestSnapshot("BTCUSDT");
            assertEquals(List.of(MarketInterval.FOUR_HOURLY, MarketInterval.FOUR_HOURLY), List.copyOf(fixture.klines));
        } finally {
            releaseRequest.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void explicitRateLimitSkipsHourlyFallbackAndSharesCooldownAcrossGateways() {
        MutableClock clock = new MutableClock("2026-12-04T12:00:10Z");
        AtomicInteger requests = new AtomicInteger();
        Fixture fixture = new Fixture(clock, interval -> requests.incrementAndGet() == 1
                ? Map.of("retCode", 10006, "retMsg", "Too many visits") : candles(0), new CountDownLatch(0));

        assertThrows(BybitRateLimitException.class, () -> fixture.gateway().latestSnapshot("BTCUSDT"));
        assertThrows(BybitRateLimitException.class, () -> fixture.gateway().latestSnapshot("SOLUSDT"));
        fixture.gateway().latestQuote("BTCUSDT");
        assertEquals(List.of(MarketInterval.FOUR_HOURLY), List.copyOf(fixture.klines));

        clock.advance(Duration.ofSeconds(2));
        fixture.gateway().latestSnapshot("BTCUSDT");
        assertEquals(List.of(MarketInterval.FOUR_HOURLY, MarketInterval.FOUR_HOURLY), List.copyOf(fixture.klines));
    }

    @Test
    void fallbackCandlesAreSharedButRefreshAtTheFourHourBoundary() {
        MutableClock clock = new MutableClock("2026-12-04T11:59:59Z");
        var hourly = List.of(candle(0), candle(3_600_000), candle(7_200_000), candle(10_800_000));
        Fixture fixture = new Fixture(clock, interval -> interval == MarketInterval.FOUR_HOURLY
                ? Map.of("result", Map.of("list", List.of())) : Map.of("result", Map.of("list", hourly)),
                new CountDownLatch(0));

        fixture.gateway().latestSnapshot("BTCUSDT");
        fixture.gateway().latestSnapshot("BTCUSDT");
        assertEquals(List.of(MarketInterval.FOUR_HOURLY, MarketInterval.HOURLY), List.copyOf(fixture.klines));
        clock.advance(Duration.ofSeconds(1));
        fixture.gateway().latestSnapshot("BTCUSDT");
        assertEquals(List.of(MarketInterval.FOUR_HOURLY, MarketInterval.HOURLY,
                MarketInterval.FOUR_HOURLY, MarketInterval.HOURLY), List.copyOf(fixture.klines));
    }

    @Test
    void monitorCandlesUseIndependentIntervalsAndRefreshAtTheMinuteBoundary() {
        MutableClock clock = new MutableClock("2026-12-04T12:00:59Z");
        Fixture fixture = new Fixture(clock, interval -> candles(0), new CountDownLatch(0));
        var gateway = fixture.gateway();

        assertEquals(Instant.ofEpochSecond(60), gateway.recentCandles("BTCUSDT", 1, 21).get(0).closeTime());
        assertEquals(Instant.ofEpochSecond(900), gateway.recentCandles("BTCUSDT", 15, 21).get(0).closeTime());
        assertEquals(Instant.ofEpochSecond(14400), gateway.recentCandles("BTCUSDT", 240, 21).get(0).closeTime());
        fixture.gateway().recentCandles("BTCUSDT", 1, 21);
        clock.advance(Duration.ofSeconds(1));
        gateway.recentCandles("BTCUSDT", 1, 21);
        gateway.recentCandles("BTCUSDT", 15, 21);

        assertEquals(List.of(MarketInterval.ONE_MINUTE, MarketInterval.FIFTEEN_MINUTES,
                MarketInterval.FOUR_HOURLY, MarketInterval.ONE_MINUTE), List.copyOf(fixture.klines));
    }

    private static Map<String,Object> candles(long start) {
        return Map.of("result", Map.of("list", List.of(candle(start))));
    }

    private static List<Object> candle(long start) {
        return List.of(start, "10", "11", "9", "10", "2");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static final class Fixture {
        final ConcurrentLinkedQueue<MarketInterval> klines = new ConcurrentLinkedQueue<>();
        final AtomicInteger tickers = new AtomicInteger();
        final BybitSdkClientFactory factory;

        Fixture(Clock clock, Function<MarketInterval, Object> candles, CountDownLatch tickerObserved) {
            BybitApiMarketRestClient client = (BybitApiMarketRestClient) Proxy.newProxyInstance(
                    BybitApiMarketRestClient.class.getClassLoader(), new Class<?>[]{BybitApiMarketRestClient.class},
                    (proxy, method, args) -> {
                        if ("getMarketTickers".equals(method.getName())) {
                            int price = tickers.incrementAndGet();
                            tickerObserved.countDown();
                            return Map.of("time", clock.millis(), "result",
                                    Map.of("list", List.of(Map.of("lastPrice", String.valueOf(price)))));
                        }
                        if ("getMarketLinesData".equals(method.getName())) {
                            MarketInterval interval = ((MarketDataRequest) args[0]).getMarketInterval();
                            klines.add(interval);
                            return candles.apply(interval);
                        }
                        throw new AssertionError(method.getName());
                    });
            factory = new BybitSdkClientFactory(new BybitSdkConfig("", "", false, false, true, false, 5000), clock) {
                @Override public BybitApiMarketRestClient createMarketRestClient() { return client; }
            };
        }

        BybitSdkMarketDataGateway gateway() {
            return new BybitSdkMarketDataGateway(factory, ProductCategory.LINEAR, new FourHourIndicatorCalculator(),
                    1, 1, new BigDecimal("2"));
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant time;

        MutableClock(String at) { time = Instant.parse(at); }
        void advance(Duration by) { time = time.plus(by); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
        @Override public Instant instant() { return time; }
    }
}
