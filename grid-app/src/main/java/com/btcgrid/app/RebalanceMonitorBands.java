package com.btcgrid.app;

import com.btcgrid.app.RebalanceMonitorRule.Interval;
import com.btcgrid.bybit.adapter.BybitSdkMarketDataGateway;
import com.btcgrid.common.indicator.FourHourIndicatorCalculator;
import com.btcgrid.common.model.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

final class RebalanceMonitorBands {
    private static final int LENGTH = 20;
    private static final BigDecimal DEVIATIONS = BigDecimal.valueOf(2);

    private final BybitSdkMarketDataGateway gateway;
    private final EventLogger eventLogger;
    private final FourHourIndicatorCalculator calculator = new FourHourIndicatorCalculator();
    private final Map<Interval, Instant> retryAfter = new EnumMap<>(Interval.class);
    private volatile Map<Interval, Band> bands = Map.of();

    RebalanceMonitorBands(BybitSdkMarketDataGateway gateway, EventLogger eventLogger) {
        this.gateway = gateway;
        this.eventLogger = eventLogger;
    }

    Band load(String symbol, Interval interval, Instant quoteAt) {
        Instant now = Instant.now();
        long closedAt = latestClose(interval, now);
        if (quoteAt == null || latestClose(interval, quoteAt) != closedAt) return null;
        Band existing = bands.get(interval);
        if (existing != null && existing.closedAtMillis() == closedAt) return existing;
        if (now.isBefore(retryAfter.getOrDefault(interval, Instant.MIN))) return null;

        List<Candle> candles;
        try {
            // Include room for the current, still forming candle.
            candles = gateway.recentCandles(symbol, interval.minutes(), LENGTH + 1);
        } catch (RuntimeException e) {
            retryAfter.put(interval, Instant.now().plusSeconds(5));
            eventLogger.warn("rebalance.monitor.bollinger.unavailable", Map.of(
                    "symbol", symbol, "interval", interval.name(), "reason", e.toString()));
            return null;
        }
        Band band = fromClosedCandles(symbol, interval, closedAt, candles);
        if (band == null || latestClose(interval, Instant.now()) != closedAt) {
            retryAfter.put(interval, Instant.now().plusSeconds(5));
            return null;
        }
        retryAfter.remove(interval);
        Map<Interval, Band> next = new EnumMap<>(Interval.class);
        next.putAll(bands);
        next.put(interval, band);
        bands = Map.copyOf(next);
        return band;
    }

    Map<Interval, Band> current(Instant now) {
        Map<Interval, Band> current = new EnumMap<>(Interval.class);
        bands.forEach((interval, band) -> {
            if (band.closedAtMillis() == latestClose(interval, now)) current.put(interval, band);
        });
        return current;
    }

    private Band fromClosedCandles(String symbol, Interval interval, long closedAt, List<Candle> candles) {
        List<Candle> closed = candles.stream()
                .filter(candle -> candle.closeTime().toEpochMilli() <= closedAt)
                .toList();
        if (closed.size() < LENGTH) return null;
        List<Candle> window = closed.subList(closed.size() - LENGTH, closed.size());
        long intervalMillis = interval.minutes() * 60_000L;
        for (int i = 0; i < LENGTH; i++) {
            Candle candle = window.get(i);
            long expectedClose = closedAt - (LENGTH - 1L - i) * intervalMillis;
            if (candle.closeTime().toEpochMilli() != expectedClose
                    || candle.openTime().toEpochMilli() != expectedClose - intervalMillis
                    || candle.close().signum() <= 0) return null;
        }
        return calculator.calculate(symbol, window, LENGTH, LENGTH, DEVIATIONS)
                .map(value -> new Band(value.bollUpper4h(), value.bollLower4h(), closedAt))
                .orElse(null);
    }

    private static long latestClose(Interval interval, Instant time) {
        return time.toEpochMilli() - Math.floorMod(time.toEpochMilli(), interval.minutes() * 60_000L);
    }

    record Band(BigDecimal upper, BigDecimal lower, long closedAtMillis) {}
}
