package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.RejectedExecutionException;

/** A client whose reading, clock and event loop a test runs by hand, on one thread. */
final class TestTransport implements PacketTransport {
    final List<Packet<?>> written = new ArrayList<>();

    /** Turns that wait for the event loop. */
    final Queue<Runnable> turns = new ArrayDeque<>();

    /** Timers that were set, whatever their delay. */
    final Queue<Runnable> timers = new ArrayDeque<>();

    /** Packets until the client stops reading. */
    int room = Integer.MAX_VALUE;

    long now;
    int flushes;
    int detached;

    /** The event loop is shut down. */
    boolean rejects;

    /** How long the client had not read when it was disconnected; -1 if it was not. */
    long disconnectedAfterNanos = -1;

    /** Runs once, within the next write, and can throw. */
    @Nullable Runnable duringWrite;

    /** Runs once, when a turn that has flushed looks whether the connection is open: after all else it does. */
    @Nullable Runnable atTurnEnd;

    private boolean flushedInTurn;
    private boolean open = true;
    private @Nullable Runnable ready;

    void runTurn() {
        this.flushedInTurn = false;
        this.turns.remove().run();
    }

    void runTurns() {
        while (!this.turns.isEmpty()) {
            this.runTurn();
        }
    }

    /** The client reads, and has room for so many packets more. */
    void read(int packets) {
        this.room = packets;
        this.ready();
    }

    void closeConnection() {
        this.open = false;
        this.ready();
    }

    private void ready() {
        if (this.ready != null) {
            this.ready.run();
        }
    }

    @Override
    public void listen(Runnable ready) {
        this.ready = ready;
    }

    @Override
    public void execute(Runnable turn) {
        if (this.rejects) {
            throw new RejectedExecutionException();
        }
        this.turns.add(turn);
    }

    @Override
    public void schedule(Runnable task, long delayNanos) {
        if (this.rejects) {
            throw new RejectedExecutionException();
        }
        this.timers.add(task);
    }

    @Override
    public long nanoTime() {
        return this.now;
    }

    @Override
    public boolean isOpen() {
        Runnable atTurnEnd = this.atTurnEnd;
        if (this.flushedInTurn && atTurnEnd != null) {
            this.atTurnEnd = null;
            atTurnEnd.run();
        }
        return this.open;
    }

    @Override
    public boolean isWritable() {
        return this.open && this.room > 0;
    }

    @Override
    public void write(Packet<?> packet) {
        this.written.add(packet);
        this.room--;
        Runnable duringWrite = this.duringWrite;
        if (duringWrite != null) {
            this.duringWrite = null;
            duringWrite.run();
        }
    }

    @Override
    public void flush() {
        this.flushes++;
        this.flushedInTurn = true;
    }

    @Override
    public void disconnect(long stalledNanos) {
        this.disconnectedAfterNanos = stalledNanos;
        this.closeConnection();
    }

    @Override
    public void detach() {
        this.detached++;
    }
}
