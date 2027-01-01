package com.synsenetwork.vanadium.redstone;

import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.Redstone;

import java.util.Arrays;

/**
 * Connected wires as they were when {@link CircuitCapture} copied them. Nothing in it ever changes, so any thread may
 * read it. A wire's index is the same in all arrays, which belong to the circuit: nobody writes to them.
 *
 * @param positions   packed block positions
 * @param states      with the power before the change
 * @param sources     the power that a wire gets from outside the circuit: from other blocks, and from wires too far
 *                    away to change
 * @param mostSources the same, if each wire beside missing terrain had the highest power that it can have.
 *                    {@code sources} has none from those
 * @param readers     for each wire the indices of those that take power from it
 * @param seeds       packed positions of the wires whose updates this circuit answers
 */
record WireCircuit(long[] positions, BlockState[] states, int[] sources, int[] mostSources, int[][] readers,
                   long[] seeds) {
    /** In place of a power that depends on terrain that is missing. */
    static final int UNDECIDED = -1;

    int size() {
        return this.positions.length;
    }

    int powerBefore(int wire) {
        return this.states[wire].getValue(RedstoneWireBlock.POWER);
    }

    /** The power of each wire, or {@link #UNDECIDED} if what is in the missing terrain makes a difference to it. */
    int[] solve() {
        int[] powers = this.spread(this.sources);
        if (!Arrays.equals(this.sources, this.mostSources)) {
            // More power at a source never means less elsewhere, so what is the same for both is right for all between.
            int[] most = this.spread(this.mostSources);
            for (int wire = 0; wire < powers.length; wire++) {
                if (powers[wire] != most[wire]) {
                    powers[wire] = UNDECIDED;
                }
            }
        }
        return powers;
    }

    /**
     * Power spreads from the sources alone, strongest first, and never from what a wire had before: a loop that has
     * lost its source goes out at once.
     */
    private int[] spread(int[] from) {
        int[] powers = from.clone();
        // A wire only ever gets less than the one it gets it from, so those of this strength are final.
        for (int power = Redstone.SIGNAL_MAX; power > Redstone.SIGNAL_MIN + 1; power--) {
            for (int wire = 0; wire < powers.length; wire++) {
                if (powers[wire] == power) {
                    for (int reader : this.readers[wire]) {
                        powers[reader] = Math.max(powers[reader], power - 1);
                    }
                }
            }
        }
        return powers;
    }
}
