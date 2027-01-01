package com.synsenetwork.vanadium.structure;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Vanilla's entries have no mixin here. {@code StructureChecks} assembles real strongholds in the live fixture. */
final class StrongholdChoicesTest {
    private static final class Weight implements PieceWeightAccess {
        private final int weight;
        private final int limit;
        private int placed;

        /** @param limit 0 for none */
        Weight(int weight, int limit) {
            this.weight = weight;
            this.limit = limit;
        }

        @Override
        public PieceWeightAccess vanadium$copy() {
            return new Weight(this.weight, this.limit);
        }

        @Override
        public int vanadium$weight() {
            return this.weight;
        }

        @Override
        public boolean vanadium$isBelowLimit() {
            return this.limit > 0 && this.placed < this.limit;
        }
    }

    private final List<Weight> weights = List.of(new Weight(40, 0), new Weight(5, 1));

    private static Weight at(StrongholdChoices choices, int index) {
        return (Weight) choices.available().get(index);
    }

    /** What one attempt places, uses up and imposes is nothing to another, nor to those that begin later. */
    @Test
    void attemptsShareNothing() {
        StrongholdChoices first = new StrongholdChoices(this.weights);
        StrongholdChoices second = new StrongholdChoices(this.weights);
        assertNotSame(at(first, 1), at(second, 1));

        at(first, 1).placed++;
        first.available().remove(at(first, 1));
        first.impose(String.class);

        for (StrongholdChoices other : List.of(second, new StrongholdChoices(this.weights))) {
            assertTrue(other.weigh());
            assertEquals(45, other.totalWeight());
            assertEquals(0, at(other, 1).placed);
            assertNull(other.imposed());
        }
        assertFalse(first.weigh());
        assertEquals(40, first.totalWeight());
        assertSame(String.class, first.imposed());
    }

    /** A kind without a limit does not keep a stronghold growing, but still counts for the weight. */
    @Test
    void endsWhenAllLimitsAreReached() {
        StrongholdChoices choices = new StrongholdChoices(this.weights);
        at(choices, 1).placed++;
        assertFalse(choices.weigh());
        assertEquals(45, choices.totalWeight());
    }
}
