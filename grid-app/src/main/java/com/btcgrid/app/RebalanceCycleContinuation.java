package com.btcgrid.app;

import java.math.BigDecimal;
import java.time.Instant;

/** Durable opt-in continuation; the original end/fills remain immutable. */
public record RebalanceCycleContinuation(
        String endExecutionId, String symbol, Instant cycleStartedAt, Instant pausedAt, Instant resumedAt,
        BigDecimal referencePrice, BigDecimal targetRatio, BigDecimal lowPrice,
        BigDecimal highPrice, boolean targetRearmed, boolean ready, BigDecimal baseGridQty
) {
    public RebalanceCycleContinuation(String endExecutionId, String symbol, Instant cycleStartedAt,
            Instant pausedAt, Instant resumedAt, BigDecimal referencePrice, BigDecimal targetRatio,
            BigDecimal lowPrice, BigDecimal highPrice, boolean targetRearmed, boolean ready) {
        this(endExecutionId, symbol, cycleStartedAt, pausedAt, resumedAt, referencePrice, targetRatio,
                lowPrice, highPrice, targetRearmed, ready, null);
    }

    public RebalanceCycleContinuation {
        if (baseGridQty != null && baseGridQty.signum() <= 0)
            throw new IllegalArgumentException("续跑单格数量必须大于零");
    }

    public boolean contains(BigDecimal price) {
        return price != null && price.compareTo(lowPrice) >= 0 && price.compareTo(highPrice) <= 0;
    }
    public RebalanceCycleContinuation verified() {
        return new RebalanceCycleContinuation(endExecutionId,symbol,cycleStartedAt,pausedAt,resumedAt,
                referencePrice,targetRatio,lowPrice,highPrice,targetRearmed,true,baseGridQty);
    }
    public RebalanceCycleContinuation rearmed() {
        return new RebalanceCycleContinuation(endExecutionId, symbol, cycleStartedAt, pausedAt, resumedAt,
                referencePrice, targetRatio, lowPrice, highPrice, true, ready, baseGridQty);
    }
}
