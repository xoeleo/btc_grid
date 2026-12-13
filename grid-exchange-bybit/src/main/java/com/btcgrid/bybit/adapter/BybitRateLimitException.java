package com.btcgrid.bybit.adapter;

public final class BybitRateLimitException extends IllegalStateException {

    public BybitRateLimitException(String message) {
        super(message);
    }
}
