package com.synsenetwork.vanadium.redstone;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/** Owns the single turn that solves one {@link WireCircuit}, on any worker. It reads nothing else. */
final class CircuitTurn implements Turn {
    private final WireCircuit circuit;
    private final long number;

    /** What {@link WireCircuit#solve} gave once the turn is done. Nobody changes it any more. */
    private final AtomicReference<int @Nullable []> powers = new AtomicReference<>();
    private final Queue<CircuitTurn> solved;
    private final LongAdder solvedByTurns;

    /**
     * @param number of its capture, higher than those before
     * @param solved gets this turn once its powers are there, on the worker
     */
    CircuitTurn(WireCircuit circuit, long number, Queue<CircuitTurn> solved, LongAdder solvedByTurns) {
        this.circuit = circuit;
        this.number = number;
        this.solved = solved;
        this.solvedByTurns = solvedByTurns;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        this.powers.set(this.circuit.solve());
        this.solved.add(this);
        // Last, so that whoever sees the count also finds the solution.
        this.solvedByTurns.increment();
        handle.retire();
    }

    WireCircuit circuit() {
        return this.circuit;
    }

    long number() {
        return this.number;
    }

    /** Null until the turn is done. Any thread. */
    int @Nullable [] powers() {
        return this.powers.get();
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the power of " + this.circuit.size() + " redstone wires around "
                + BlockPos.of(this.circuit.positions()[0]).toShortString();
    }
}
