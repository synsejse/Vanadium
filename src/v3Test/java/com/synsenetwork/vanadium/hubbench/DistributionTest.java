package com.synsenetwork.vanadium.hubbench;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DistributionTest {
    @Test
    void smallValuesAreExact() {
        Distribution values = new Distribution();
        for (int value = 0; value <= 100; value++) {
            values.add(value);
        }

        assertEquals(0, values.quantile(0.001));
        assertEquals(50, values.quantile(0.5));
        assertEquals(99, values.quantile(0.99));
        assertEquals(100, values.quantile(1));
    }

    @Test
    void everyValueIsAtMostAStepBelowItsQuantile() {
        for (int bit = 0; bit < Long.SIZE - 1; bit++) {
            long power = 1L << bit;
            for (long value : new long[]{power - 1, power, power + power / 3}) {
                Distribution values = new Distribution();
                values.add(value);
                values.add(Long.MAX_VALUE);

                long quantile = values.quantile(0.5);
                assertTrue(quantile >= value && quantile - value <= value / 64, value + " became " + quantile);
            }
        }
    }

    @Test
    void noQuantileExceedsTheLargestValue() {
        Distribution values = new Distribution();
        values.add(1_000_001);

        assertEquals(1_000_001, values.quantile(0.5));
        assertEquals(1_000_001, values.max());
    }

    @Test
    void addsUpTheValuesOfSeveral() {
        Distribution first = new Distribution();
        first.add(1);
        Distribution second = new Distribution();
        second.add(2);
        second.add(1_000);

        first.addAll(second);

        assertEquals(3, first.count());
        assertEquals(2, first.quantile(0.5));
        assertEquals(1_000, first.max());
    }

    @Test
    void hasNothingToSayWithoutValues() {
        Distribution none = new Distribution();

        assertEquals(0, none.quantile(0.5));
        assertEquals("{\"count\":0}", none.millis().toString());
        assertThrows(IllegalArgumentException.class, () -> none.add(-1));
    }
}
