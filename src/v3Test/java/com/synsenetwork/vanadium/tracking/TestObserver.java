package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.session.OutputLimits;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.session.PacketTransport;
import com.synsenetwork.vanadium.session.SharedPacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * A viewer whose event loop and reading a test runs by hand. As on a real connection, what vanilla sends and the turns
 * of the output are tasks of one loop, and vanilla writes whether the client reads or not. It replaces markers where
 * {@code ConnectionMixin} does.
 */
final class TestObserver implements ServerPlayerConnection, PacketTransport {
    /** In place of vanilla's packet, which needs Minecraft's registries. */
    record Added(int entity) implements Packet<ClientGamePacketListener> {
        @Override
        public PacketType<? extends Packet<ClientGamePacketListener>> type() {
            return GamePacketTypes.CLIENTBOUND_ADD_ENTITY;
        }

        @Override
        public void handle(ClientGamePacketListener listener) {
            throw new UnsupportedOperationException("Nobody receives it");
        }
    }

    final List<Packet<?>> written = new ArrayList<>();

    /** Those of {@link #written} that came with bytes for everyone. */
    final List<SharedPacket<?>> shared = new ArrayList<>();
    final Queue<Runnable> loop = new ConcurrentLinkedQueue<>();

    /** What the output may write until the client stops reading. */
    int room = Integer.MAX_VALUE;

    private final OutputLimits limits;
    private ObserverSession session;

    /** The latest output's. */
    private @Nullable Runnable ready;

    TestObserver(int queuedPackets) {
        this.limits = new OutputLimits(queuedPackets, 1 << 20, 16, 1 << 20, Long.MAX_VALUE);
        this.session = new ObserverSession(PacketOutput.open(this, this.limits));
    }

    /** The connection leaves the play phase and comes back. */
    void restartPlay() {
        this.session.close();
        this.session = new ObserverSession(PacketOutput.open(this, this.limits));
    }

    /** As vanilla's {@code ServerEntity.addPairing}, with the hook. */
    void add(EntityMotion motion, int entity, ServerEntityAccess tracker) {
        this.send(new Added(entity));
        motion.addViewer(this, tracker);
    }

    /** As vanilla's {@code ServerEntity.removePairing}, with the hook. */
    void remove(EntityMotion motion, int entity) {
        motion.removeViewer(this);
        this.send(new ClientboundRemoveEntitiesPacket(entity));
    }

    void runLoop() {
        for (Runnable task = this.loop.poll(); task != null; task = this.loop.poll()) {
            task.run();
        }
    }

    /** The client reads again. */
    void read() {
        this.room = Integer.MAX_VALUE;
        if (this.ready != null) {
            this.ready.run();
        }
        this.runLoop();
    }

    /** What the client was sent, such as {@code "add 7"}, {@code "move 7 to 1.5"} and {@code "remove 7"}. */
    List<String> story() {
        List<String> story = new ArrayList<>();
        for (Packet<?> packet : this.written) {
            story.add(switch (packet) {
                case Added added -> "add " + added.entity();
                case ClientboundRemoveEntitiesPacket removed -> "remove " + removed.entityIds().getInt(0);
                case ClientboundEntityPositionSyncPacket moved -> "move " + moved.id() + " to " + x(moved);
                default -> packet.getClass().getSimpleName();
            });
        }
        return story;
    }

    static double x(ClientboundEntityPositionSyncPacket moved) {
        Vec3 position = moved.position().endPosition();
        return position.x;
    }

    @Override
    public void send(Packet<?> packet) {
        this.loop.add(() -> this.writeNow(packet));
    }

    private void writeNow(Packet<?> packet) {
        Packet<?> replaced = this.session.atWrite(packet);
        if (replaced != null) {
            this.written.add(replaced);
        }
    }

    @Override
    public ServerPlayer getPlayer() {
        throw new UnsupportedOperationException("There is no live player");
    }

    @Override
    public void listen(Runnable ready) {
        this.ready = ready;
    }

    @Override
    public void execute(Runnable turn) {
        this.loop.add(turn);
    }

    @Override
    public void schedule(Runnable task, long delayNanos) {
    }

    @Override
    public long nanoTime() {
        return 0;
    }

    @Override
    public boolean isOpen() {
        return true;
    }

    @Override
    public boolean isWritable() {
        return this.room > 0;
    }

    @Override
    public void write(Packet<?> packet) {
        this.room--;
        this.writeNow(packet);
    }

    @Override
    public void writeShared(SharedPacket<?> packet) {
        this.shared.add(packet);
        this.write(packet.packet());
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
