package com.btcgrid.bybit.adapter;

import com.btcgrid.common.model.Candle;
import com.btcgrid.common.model.ProductCategory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

final class BybitKlineCache {
    private static final Duration CACHE_TTL = Duration.ofSeconds(5);
    private static final Duration RATE_LIMIT_COOLDOWN = Duration.ofSeconds(2);

    private final Clock clock;
    private final Map<Key, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> retryAt = new AtomicReference<>(Instant.MIN);

    BybitKlineCache(Clock clock) {
        this.clock = clock;
    }

    List<Candle> load(ProductCategory category, String symbol, int intervalMinutes, int limit,
                      Supplier<List<Candle>> request) {
        Entry entry = entries.computeIfAbsent(new Key(category, symbol, intervalMinutes, limit), key -> new Entry());
        synchronized (entry) {
            Instant started = clock.instant();
            if (started.isBefore(entry.expiresAt)) return entry.candles;
            Instant retry = retryAt.get();
            if (started.isBefore(retry)) {
                throw new BybitRateLimitException("Bybit K-line request cooling down until " + retry);
            }
            List<Candle> candles;
            try {
                candles = List.copyOf(request.get());
            } catch (BybitRateLimitException e) {
                Instant next = clock.instant().plus(RATE_LIMIT_COOLDOWN);
                retryAt.accumulateAndGet(next, (previous, candidate) -> previous.isAfter(candidate) ? previous : candidate);
                throw e;
            }
            long intervalSeconds = intervalMinutes * 60L;
            Instant nextBar = Instant.ofEpochSecond(
                    (Math.floorDiv(started.getEpochSecond(), intervalSeconds) + 1) * intervalSeconds);
            Instant expiresAt = started.plus(CACHE_TTL);
            entry.expiresAt = expiresAt.isBefore(nextBar) ? expiresAt : nextBar;
            entry.candles = candles;
            return candles;
        }
    }

    private record Key(ProductCategory category, String symbol, int intervalMinutes, int limit) {}

    private static final class Entry {
        private Instant expiresAt = Instant.MIN;
        private List<Candle> candles = List.of();
    }
}
