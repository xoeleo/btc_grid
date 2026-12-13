package com.btcgrid.bybit.adapter;

import com.btcgrid.common.model.InstrumentSpec;
import com.btcgrid.common.model.MarketSnapshot;
import java.math.BigDecimal;
import java.time.Instant;

public interface BybitMarketDataGateway {

    InstrumentSpec loadInstrumentSpec(String symbol);

    MarketSnapshot latestSnapshot(String symbol);

    default MarketQuote latestQuote(String symbol) {
        MarketSnapshot snapshot = latestSnapshot(symbol);
        return new MarketQuote(snapshot.timestamp(), snapshot.lastPrice(), snapshot.markPrice());
    }

    record MarketQuote(Instant timestamp, BigDecimal lastPrice, BigDecimal markPrice) {}
}
