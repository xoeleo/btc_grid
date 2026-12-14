package com.btcgrid.bybit.adapter;

import com.btcgrid.common.indicator.IndicatorCalculator;
import com.btcgrid.common.model.Candle;
import com.btcgrid.common.model.InstrumentSpec;
import com.btcgrid.common.model.MarketSnapshot;
import com.btcgrid.common.model.ProductCategory;
import com.bybit.api.client.domain.market.MarketInterval;
import com.bybit.api.client.domain.market.request.MarketDataRequest;
import com.bybit.api.client.restApi.BybitApiMarketRestClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public class BybitSdkMarketDataGateway implements BybitMarketDataGateway {

    private static final long FOUR_HOUR_MILLIS = 4L * 60L * 60L * 1000L;
    private static final long ONE_HOUR_MILLIS = 60L * 60L * 1000L;

    private final BybitSdkClientFactory clientFactory;
    private final ProductCategory category;
    private final IndicatorCalculator indicatorCalculator;
    private final int emaLength4h;
    private final int bollLength4h;
    private final BigDecimal bollStdDevMultiplier;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    public BybitSdkMarketDataGateway(
            BybitSdkClientFactory clientFactory,
            ProductCategory category,
            IndicatorCalculator indicatorCalculator,
            int emaLength4h,
            int bollLength4h,
            BigDecimal bollStdDevMultiplier
    ) {
        this.clientFactory = clientFactory;
        this.category = category;
        this.indicatorCalculator = indicatorCalculator;
        this.emaLength4h = emaLength4h;
        this.bollLength4h = bollLength4h;
        this.bollStdDevMultiplier = bollStdDevMultiplier;
    }

    @Override
    public InstrumentSpec loadInstrumentSpec(String symbol) {
        BybitApiMarketRestClient marketClient = clientFactory.createMarketRestClient();
        MarketDataRequest request = MarketDataRequest.builder()
                .category(BybitSdkMapper.toCategory(category))
                .symbol(symbol)
                .limit(1)
                .build();
        JsonNode root = OBJECT_MAPPER.valueToTree(marketClient.getInstrumentsInfo(request));
        JsonNode instruments = root.path("result").path("list");
        if (!instruments.isArray() || instruments.isEmpty()) {
            throw new IllegalStateException("No instrument info returned for symbol " + symbol);
        }
        return BybitSdkMapper.toInstrumentSpec(symbol, instruments.get(0));
    }

    @Override
    public MarketSnapshot latestSnapshot(String symbol) {
        BybitApiMarketRestClient marketClient = clientFactory.createMarketRestClient();
        MarketQuote quote = readQuote(marketClient, category, symbol);
        int requiredCandles = Math.max(emaLength4h, bollLength4h) + 20;
        List<Candle> candles = clientFactory.klineCache().load(category, symbol, 240, requiredCandles,
                () -> loadFourHourCandles(marketClient, symbol, requiredCandles));
        return indicatorCalculator.calculate(symbol, candles, emaLength4h, bollLength4h, bollStdDevMultiplier)
                .map(indicators -> new MarketSnapshot(symbol, quote.timestamp(), quote.lastPrice(), quote.markPrice(), indicators))
                .orElseThrow(() -> new IllegalStateException("Insufficient 4H candles to calculate indicators for " + symbol));
    }

    @Override
    public MarketQuote latestQuote(String symbol) {
        return latestQuote(clientFactory, category, symbol);
    }

    public List<Candle> recentCandles(String symbol, int intervalMinutes, int limit) {
        MarketInterval interval = switch (intervalMinutes) {
            case 1 -> MarketInterval.ONE_MINUTE;
            case 15 -> MarketInterval.FIFTEEN_MINUTES;
            case 240 -> MarketInterval.FOUR_HOURLY;
            default -> throw new IllegalArgumentException("Unsupported candle interval: " + intervalMinutes);
        };
        return clientFactory.klineCache().load(category, symbol, intervalMinutes, limit, () -> {
            BybitApiMarketRestClient marketClient = clientFactory.createMarketRestClient();
            return interval == MarketInterval.FOUR_HOURLY
                    ? loadFourHourCandles(marketClient, symbol, limit)
                    : loadCandles(marketClient, symbol, interval, limit, intervalMinutes * 60_000L);
        });
    }

    public static MarketQuote latestQuote(BybitSdkClientFactory factory, ProductCategory category, String symbol) {
        return readQuote(factory.createMarketRestClient(), category, symbol);
    }

    private static MarketQuote readQuote(BybitApiMarketRestClient marketClient, ProductCategory category, String symbol) {
        JsonNode tickerRoot = OBJECT_MAPPER.valueToTree(marketClient.getMarketTickers(
                MarketDataRequest.builder()
                        .category(BybitSdkMapper.toCategory(category))
                        .symbol(symbol)
                        .build()
        ));
        JsonNode tickerList = tickerRoot.path("result").path("list");
        if (!tickerList.isArray() || tickerList.isEmpty()) {
            throw new IllegalStateException("No ticker returned for symbol " + symbol);
        }

        JsonNode ticker = tickerList.get(0);
        BigDecimal lastPrice = BybitSdkMapper.decimal(ticker.path("lastPrice").asText());
        BigDecimal markPrice = ticker.hasNonNull("markPrice") && !ticker.path("markPrice").asText().isBlank()
                ? BybitSdkMapper.decimal(ticker.path("markPrice").asText())
                : lastPrice;
        long responseTime = tickerRoot.path("time").asLong(Instant.now().toEpochMilli());
        return new MarketQuote(Instant.ofEpochMilli(responseTime), lastPrice, markPrice);
    }

    public BybitSdkClientFactory clientFactory() {
        return clientFactory;
    }

    private List<Candle> loadFourHourCandles(BybitApiMarketRestClient marketClient, String symbol,
                                            int requiredFourHourCandles) {
        RuntimeException fourHourFailure = null;
        try {
            List<Candle> fourHourCandles = loadCandles(marketClient, symbol, MarketInterval.FOUR_HOURLY, requiredFourHourCandles, FOUR_HOUR_MILLIS);
            if (!fourHourCandles.isEmpty()) {
                return fourHourCandles;
            }
        } catch (BybitRateLimitException e) {
            throw e;
        } catch (RuntimeException e) {
            fourHourFailure = e;
        }
        List<Candle> hourlyCandles;
        try {
            hourlyCandles = loadCandles(marketClient, symbol, MarketInterval.HOURLY,
                    requiredFourHourCandles * 4, ONE_HOUR_MILLIS);
        } catch (RuntimeException e) {
            if (fourHourFailure != null) e.addSuppressed(fourHourFailure);
            throw e;
        }
        List<Candle> aggregated = aggregateFourHourCandles(symbol, hourlyCandles);
        if (aggregated.isEmpty()) {
            IllegalStateException exception = new IllegalStateException("No kline data returned for symbol " + symbol + " on 4H or 1H intervals");
            if (fourHourFailure != null) {
                exception.addSuppressed(fourHourFailure);
            }
            throw exception;
        }
        return aggregated;
    }

    private List<Candle> loadCandles(
            BybitApiMarketRestClient marketClient,
            String symbol,
            MarketInterval interval,
            int limit,
            long intervalMillis
    ) {
        JsonNode klineRoot = OBJECT_MAPPER.valueToTree(marketClient.getMarketLinesData(
                MarketDataRequest.builder()
                        .category(BybitSdkMapper.toCategory(category))
                        .symbol(symbol)
                        .marketInterval(interval)
                        .limit(limit)
                        .build()
        ));
        if ("10006".equals(klineRoot.path("retCode").asText())) {
            throw new BybitRateLimitException("Bybit K-line rate limited for " + symbol
                    + " interval=" + interval.getIntervalId() + " response=" + klineRoot);
        }
        JsonNode klineList = klineRoot.path("result").path("list");
        if (!klineList.isArray()) {
            throw new IllegalStateException("No kline data returned for symbol " + symbol
                    + " interval=" + interval.getIntervalId()
                    + " response=" + klineRoot);
        }
        List<Candle> candles = new ArrayList<>();
        for (JsonNode klineNode : klineList) {
            candles.add(BybitSdkMapper.toCandle(symbol, klineNode, intervalMillis));
        }
        candles.sort(Comparator.comparing(Candle::openTime));
        return candles;
    }

    private List<Candle> aggregateFourHourCandles(String symbol, List<Candle> hourlyCandles) {
        Map<Long, List<Candle>> grouped = new TreeMap<>();
        for (Candle candle : hourlyCandles) {
            long bucket = (candle.openTime().toEpochMilli() / FOUR_HOUR_MILLIS) * FOUR_HOUR_MILLIS;
            grouped.computeIfAbsent(bucket, ignored -> new ArrayList<>()).add(candle);
        }

        List<Candle> aggregated = new ArrayList<>();
        for (Map.Entry<Long, List<Candle>> entry : grouped.entrySet()) {
            List<Candle> group = entry.getValue();
            if (group.size() != 4) {
                continue;
            }
            group.sort(Comparator.comparing(Candle::openTime));
            Candle first = group.get(0);
            Candle last = group.get(group.size() - 1);
            if (!first.openTime().equals(Instant.ofEpochMilli(entry.getKey()))
                    || !group.get(1).openTime().equals(first.closeTime())
                    || !group.get(2).openTime().equals(group.get(1).closeTime())
                    || !last.openTime().equals(group.get(2).closeTime())) {
                continue;
            }
            BigDecimal high = group.stream()
                    .map(Candle::high)
                    .max(Comparator.naturalOrder())
                    .orElse(first.high());
            BigDecimal low = group.stream()
                    .map(Candle::low)
                    .min(Comparator.naturalOrder())
                    .orElse(first.low());
            BigDecimal volume = group.stream()
                    .map(Candle::volume)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            aggregated.add(new Candle(
                    symbol,
                    Instant.ofEpochMilli(entry.getKey()),
                    last.closeTime(),
                    first.open(),
                    high,
                    low,
                    last.close(),
                    volume
            ));
        }
        return aggregated;
    }
}
