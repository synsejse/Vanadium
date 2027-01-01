package com.synsenetwork.vanadium.action;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One connection's packets in vanilla's queue, in their order. The server thread can handle the first of them before
 * that queue gets there, and never one before those ahead of it. Vanilla's queue keeps its entries, and asks
 * {@link #begin} at each.
 */
final class ArrivedPackets {
    /** Neither handled nor skipped. The event loop adds to it, and the host takes from it. */
    private final Queue<Packet<?>> waiting = new ConcurrentLinkedQueue<>();

    /** At least as many starts and ends of a break as are in {@link #waiting}. */
    private final AtomicInteger breaks = new AtomicInteger();

    /** The host's: handled already, while vanilla's queue still has them. They come before all that wait. */
    private final Queue<Packet<?>> early = new ArrayDeque<>();

    /** Whether the client waits for an answer to it that can come before the next tick. */
    static boolean isBreak(Packet<?> packet) {
        return packet instanceof ServerboundPlayerActionPacket action && switch (action.getAction()) {
            case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK -> true;
            default -> false;
        };
    }

    /** Event loop, before vanilla's queue has it. */
    void add(Packet<?> packet) {
        if (isBreak(packet)) {
            this.breaks.incrementAndGet();
        }
        this.waiting.add(packet);
    }

    /** Host. Whether it is worth going on with {@link #next}. */
    boolean hasBreak() {
        return this.breaks.get() > 0;
    }

    /** Host. Null if none waits. */
    @Nullable Packet<?> next() {
        return this.waiting.peek();
    }

    /** Host, directly before it handles {@link #next} ahead of vanilla's queue. */
    void takeNext() {
        this.early.add(this.remove());
    }

    /** Host, when vanilla's queue gets to the packet. False if it was handled already. */
    boolean begin(Packet<?> packet) {
        if (this.early.peek() == packet) {
            this.early.remove();
            return false;
        }
        if (this.waiting.peek() == packet) {
            this.remove();
        }
        return true;
    }

    private Packet<?> remove() {
        Packet<?> packet = this.waiting.remove();
        if (isBreak(packet)) {
            this.breaks.decrementAndGet();
        }
        return packet;
    }
}
