package com.btcgrid.app;

import com.btcgrid.app.RebalancePriceRangeStore.Curve;
import com.btcgrid.app.RebalancePriceRangeStore.Range;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class RebalancePriceRangeStoreTest {
    private final Range smooth = new Range(BigDecimal.ZERO, new BigDecimal("150000"), Curve.SMOOTHSTEP);

    @Test
    void smoothstepMatchesResearchAndRejectsInvalidQuotes() {
        assertNull(smooth.targetRatio(null));
        assertNull(smooth.targetRatio(BigDecimal.ZERO));
        assertEquals(0.896, ratio(30000), 1e-12);
        assertEquals(0.761144966076, ratio(47676.7), 1e-12);
        assertEquals(0.5, ratio(75000), 1e-12);
        assertEquals(0.104, ratio(120000), 1e-12);
        assertEquals(0.0, ratio(150000), 1e-12);
        assertEquals(0.0, ratio(190000), 1e-12);
        for (int i = 1; i < 1500; i++) {
            assertTrue(ratio(100 * i) >= ratio(100 * (i + 1)));
            assertEquals(1.0, ratio(100 * i) + ratio(150000 - 100 * i), 1e-11);
        }
    }

    private double ratio(double price) {
        return smooth.targetRatio(BigDecimal.valueOf(price)).doubleValue();
    }

    @Test
    void preservesLegacyConfigAndRoundTripsCurve(@TempDir Path dir) throws IOException {
        Path path = dir.resolve("range.properties");
        var store = new RebalancePriceRangeStore(path);
        assertEquals(Curve.LINEAR, store.load().curve());
        Files.writeString(path, "lowPrice=60000\nhighPrice=200000\n");
        Range old = store.load();
        assertEquals(Curve.LINEAR, old.curve());
        assertEquals(0.75, old.targetRatio(BigDecimal.valueOf(95000)).doubleValue(), 1e-12);
        assertEquals(BigDecimal.ONE, old.targetRatio(BigDecimal.ONE));
        store.save(smooth);
        assertEquals(smooth, store.load());
        Files.writeString(path, "lowPrice=0\nhighPrice=150000\ncurve=UNKNOWN\n");
        assertThrows(IOException.class, store::load);
        assertThrows(IllegalArgumentException.class, () -> new Range(BigDecimal.ZERO, BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new Range(BigDecimal.ONE.negate(), BigDecimal.TEN));
    }
}
