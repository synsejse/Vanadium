package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.session.PacketTransport;
import net.minecraft.core.BlockPos;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Executor;

/** A connection whose event loop the test runs by hand, on its own thread. Vanilla's packets and ours go through it. */
final class ReadingClient implements PacketTransport, Executor {
    /** What vanilla tells of a block. */
    record BlockSent(BlockPos pos, boolean isBroken) implements Packet<PacketListener> {
        private static final PacketType<BlockSent> TYPE =
                new PacketType<>(PacketFlow.CLIENTBOUND, Identifier.withDefaultNamespace("test_block"));

        @Override
        public PacketType<BlockSent> type() {
            return TYPE;
        }

        @Override
        public void handle(PacketListener listener) {
            throw new UnsupportedOperationException("Nobody receives it");
        }
    }

    /** Vanilla's respawn packet, as far as the client's predictions go. */
    record LevelSent(ResourceKey<Level> level) implements Packet<PacketListener> {
        private static final PacketType<LevelSent> TYPE =
                new PacketType<>(PacketFlow.CLIENTBOUND, Identifier.withDefaultNamespace("test_level"));

        @Override
        public PacketType<LevelSent> type() {
            return TYPE;
        }

        @Override
        public void handle(PacketListener listener) {
            throw new UnsupportedOperationException("Nobody receives it");
        }
    }

    final List<Packet<?>> written = new ArrayList<>();
    private final Queue<Runnable> tasks = new ArrayDeque<>();
    private Runnable ready = () -> { };
    private boolean reads = true;
    private boolean open = true;

    /** Vanilla doesn't look whether the client reads. */
    void sendVanilla(Packet<?> packet) {
        this.execute(() -> this.written.add(packet));
    }

    void runEventLoop() {
        Runnable task;
        while ((task = this.tasks.poll()) != null) {
            task.run();
        }
    }

    void setReads(boolean reads) {
        this.reads = reads;
        this.ready.run();
    }

    void closeConnection() {
        this.open = false;
        this.ready.run();
    }

    @Override
    public void listen(Runnable ready) {
        this.ready = ready;
    }

    @Override
    public void execute(Runnable task) {
        this.tasks.add(task);
    }

    /** No client here is slow for long enough. */
    @Override
    public void schedule(Runnable task, long delayNanos) {
    }

    @Override
    public long nanoTime() {
        return 0;
    }

    @Override
    public boolean isOpen() {
        return this.open;
    }

    @Override
    public boolean isWritable() {
        return this.open && this.reads;
    }

    @Override
    public void write(Packet<?> packet) {
        this.written.add(packet);
    }

    @Override
    public void flush() {
    }

    @Override
    public void disconnect(long stalledNanos) {
        throw new AssertionError("The client was disconnected");
    }

    @Override
    public void detach() {
    }
}
