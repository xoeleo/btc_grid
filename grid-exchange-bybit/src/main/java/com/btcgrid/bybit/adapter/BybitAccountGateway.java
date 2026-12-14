package com.btcgrid.bybit.adapter;

import com.btcgrid.common.model.AccountAssetSnapshot;
import com.btcgrid.common.model.ProductCategory;

public interface BybitAccountGateway {
    record RebalanceAccounts(
            AccountAssetSnapshot trading,
            AccountAssetSnapshot ratio,
            String reserveSubaccountUid,
            String reserveIssue
    ) { }

    AccountAssetSnapshot walletSnapshot(
            String accountType,
            String baseCoin,
            String quoteCoin,
            ProductCategory positionCategory,
            String symbol
    );

    default RebalanceAccounts rebalanceAccounts(
            String accountType,
            String baseCoin,
            String quoteCoin,
            ProductCategory positionCategory,
            String symbol
    ) {
        AccountAssetSnapshot trading = walletSnapshot(accountType, baseCoin, quoteCoin, positionCategory, symbol);
        return new RebalanceAccounts(trading, trading, "", "");
    }

    default AccountAssetSnapshot tradingWalletSnapshot(
            String accountType,
            String baseCoin,
            String quoteCoin,
            ProductCategory positionCategory,
            String symbol
    ) {
        return walletSnapshot(accountType, baseCoin, quoteCoin, positionCategory, symbol);
    }
}
