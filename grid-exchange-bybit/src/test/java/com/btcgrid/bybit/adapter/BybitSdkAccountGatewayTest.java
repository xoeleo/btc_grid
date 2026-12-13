package com.btcgrid.bybit.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.btcgrid.common.model.AccountAssetSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class BybitSdkAccountGatewayTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final BybitSdkAccountGateway gateway = new BybitSdkAccountGateway(null);

    @Test
    void readsUnifiedAccountCoinFromCategoryLayout() throws Exception {
        JsonNode account = objectMapper.readTree("""
                {
                  "accountType": "UnifiedTradingAccount",
                  "categories": [{
                    "category": "CRYPTO",
                    "coinDetail": [{"coin": "BTC", "equity": "2.00083871"}]
                  }]
                }
                """);

        assertEquals(new BigDecimal("2.00083871"), gateway.accountCoinBalance(account, "BTC"));
    }

    @Test
    void readsEarnAndFundingLayoutsWithoutDoubleCounting() throws Exception {
        JsonNode earn = objectMapper.readTree("""
                {
                  "accountType": "Earn",
                  "categories": [{
                    "category": "Easy Earn",
                    "coinDetail": [{"coin": "BTC", "equity": "3.03563211"}]
                  }]
                }
                """);
        JsonNode funding = objectMapper.readTree("""
                {
                  "accountType": "FundingAccount",
                  "coinDetail": [{"coin": "BTC", "equity": "0.00010842"}],
                  "categories": [{"coinDetail": [{"coin": "BTC", "equity": "99"}]}]
                }
                """);

        assertEquals(new BigDecimal("3.03563211"), gateway.accountCoinBalance(earn, "BTC"));
        assertEquals(new BigDecimal("0.00010842"), gateway.accountCoinBalance(funding, "BTC"));
    }

    @Test
    void keepsCombinedExposureAndEquityStableAcrossAnInternalBtcTransfer() {
        Instant now = Instant.parse("2026-11-25T06:42:02Z");
        var before = combineAt(now, "5", "600", "0.1", "10");
        var after = combineAt(now, "4", "500", "1.1", "110");

        assertEquals(before.netBaseQty(), after.netBaseQty());
        assertEquals(before.totalEquityUsdt(), after.totalEquityUsdt());
        assertEquals(new BigDecimal("6.1"), after.netBaseQty());
        assertEquals(new BigDecimal("610"), after.totalEquityUsdt());
        assertEquals(BigDecimal.ONE, after.contractPositionQty());
    }

    @Test
    void refusesAReserveTransferThatOverlapsTheMainAccountRead() {
        Instant now = Instant.parse("2026-11-25T06:42:02Z");
        var before = reserve(now.minusSeconds(2), "0.1", "10");
        var after = reserve(now, "1.1", "110");

        assertThrows(IllegalStateException.class,
                () -> BybitSdkAccountGateway.combineReserve(trading(now, "5", "600"), before, after, now));
    }

    private AccountAssetSnapshot combineAt(Instant now, String mainBtc, String mainEquity, String reserveBtc, String reserveEquity) {
        return BybitSdkAccountGateway.combineReserve(trading(now, mainBtc, mainEquity),
                reserve(now.minusSeconds(2), reserveBtc, reserveEquity), reserve(now, reserveBtc, reserveEquity), now);
    }

    private AccountAssetSnapshot trading(Instant now, String btc, String equity) {
        BigDecimal base = new BigDecimal(btc);
        return new AccountAssetSnapshot(now.minusSeconds(1), "UNIFIED", "BTC", "USDT", base,
                BigDecimal.ZERO, BigDecimal.ONE, base.add(BigDecimal.ONE), new BigDecimal(equity));
    }

    private BybitSdkAccountGateway.AssetOverview reserve(Instant at, String btc, String equity) {
        return new BybitSdkAccountGateway.AssetOverview(at, new BigDecimal(equity), new BigDecimal(btc), BigDecimal.ZERO);
    }
}
