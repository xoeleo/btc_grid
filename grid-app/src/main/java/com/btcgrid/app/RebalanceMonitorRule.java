package com.btcgrid.app;

import com.btcgrid.common.model.TradeSide;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.UUID;

/** One ordered trigger for the single rebalance Cycle executor. */
public record RebalanceMonitorRule(
        String id,
        String name,
        boolean enabled,
        TradeSide side,
        Trigger trigger,
        BigDecimal triggerPrice,
        BigDecimal initialSteps,
        BigDecimal gridQty,
        BigDecimal targetRatio,
        @JsonInclude(JsonInclude.Include.NON_NULL) BollingerCondition bollinger
) {
    static final int MAX_TARGET_PERCENT = 150;
    private static final BigDecimal MAX_TARGET_RATIO = BigDecimal.valueOf(MAX_TARGET_PERCENT, 2);

    public enum Trigger {
        BELOW, ABOVE;

        boolean matches(BigDecimal price, BigDecimal threshold) {
            int comparison = price.compareTo(threshold);
            return this == BELOW ? comparison < 0 : comparison > 0;
        }
    }

    public enum Interval {
        H4(240), M15(15), M1(1);

        private final int minutes;

        Interval(int minutes) { this.minutes = minutes; }

        int minutes() { return minutes; }
    }

    public record BollingerCondition(Interval interval, Trigger trigger) {
        public BollingerCondition {
            if (interval == null || trigger == null)
                throw new IllegalArgumentException("布林带条件必须选择周期和价格位置");
        }

        boolean matches(BigDecimal price, RebalanceMonitorBands.Band band) {
            return band != null && trigger.matches(price, trigger == Trigger.BELOW ? band.lower() : band.upper());
        }
    }

    public RebalanceMonitorRule(String id, String name, boolean enabled, TradeSide side,
                                Trigger trigger, BigDecimal triggerPrice, BigDecimal initialSteps,
                                BigDecimal gridQty, BigDecimal targetRatio) {
        this(id, name, enabled, side, trigger, triggerPrice, initialSteps, gridQty, targetRatio, null);
    }

    public RebalanceMonitorRule validated() {
        String key = id == null || id.isBlank() ? UUID.randomUUID().toString() : id.trim();
        if (!key.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("监控 ID 无效");
        if (side == null || trigger == null || triggerPrice == null || initialSteps == null
                || gridQty == null || targetRatio == null) throw new IllegalArgumentException("监控条件不能为空");
        if (triggerPrice.signum() <= 0 || initialSteps.signum() <= 0 || gridQty.signum() <= 0)
            throw new IllegalArgumentException("触发价、起始倍数和单格数量必须大于 0");
        if (targetRatio.signum() < 0 || targetRatio.compareTo(MAX_TARGET_RATIO) > 0)
            throw new IllegalArgumentException("目标 BTC 比例必须在 0% 到 " + MAX_TARGET_PERCENT + "% 之间");
        return new RebalanceMonitorRule(key, name == null ? "" : name.trim(), enabled, side, trigger,
                triggerPrice, initialSteps, gridQty, targetRatio, bollinger);
    }

    public boolean matches(BigDecimal price, BigDecimal ratio) {
        return bollinger == null && matchesPriceAndRatio(price, ratio);
    }

    boolean matchesPriceAndRatio(BigDecimal price, BigDecimal ratio) {
        if (!enabled || price == null || ratio == null) return false;
        if (!trigger.matches(price, triggerPrice)) return false;
        return side == TradeSide.BUY
                ? ratio.compareTo(targetRatio) < 0 : ratio.compareTo(targetRatio) > 0;
    }
}
