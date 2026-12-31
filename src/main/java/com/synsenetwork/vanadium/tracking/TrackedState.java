package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.network.FrameEncoder;
import com.synsenetwork.vanadium.network.FrameFormat;
import com.synsenetwork.vanadium.stage.LevelCrash;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.MovementPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * What an {@link EntityTracker} keeps for one entity besides vanilla's tracker. The watchers ({@code seenBy}) change
 * only on the server thread, outside waves; workers read them in every wave.
 */
public final class TrackedState {
    /** Above vanilla's limit, so the next update carries the absolute position. */
    private static final int FORCE_TELEPORT = 1 << 16;

    private static final int MIN_SPAWN_BYTES = 256;

    /** What the clients know of an entity. */
    enum Presence {
        /** Added since the last tracking wave: no client has it. */
        QUEUED,

        /** In its first tracking wave. */
        APPEARING,

        /** Broadcasts go to its watchers. */
        KNOWN
    }

    /**
     * What makes the entity appear to a client in {@code tick}: frames for everyone, then what has to be sent to each
     * one itself.
     */
    record Spawn(int tick, byte[] frames, List<Packet<?>> rest) {
    }

    private final ChunkMap.TrackedEntity tracker;
    private final ServerLevel level;

    /** Set once, when the entity leaves the level; it may never have had a slot. */
    private volatile boolean removed;

    /** Index into the tracker's slices, or -1 without one. Only the server thread assigns it. */
    private int slot = -1;

    /** Only the server thread changes it, outside waves. */
    private Presence presence = Presence.QUEUED;

    /** What was broadcast about this entity while it was {@link Presence#QUEUED}, for those it appears to first. */
    private @Nullable List<Packet<?>> kept;

    /** Collects this entity's changes at the moment, so that its broadcasts become that slice's frames. */
    private @Nullable EntitySlice collecting;

    /** The position whose changes were collected last. */
    private @Nullable Vec3 position;

    /** The last one that was made. */
    private volatile @Nullable Spawn spawn;

    public TrackedState(ChunkMap.TrackedEntity tracker, ServerLevel level) {
        this.tracker = tracker;
        this.level = level;
    }

    ChunkMap.TrackedEntity tracker() {
        return this.tracker;
    }

    Entity entity() {
        return this.tracker.entity;
    }

    boolean isRemoved() {
        return this.removed;
    }

    void markRemoved() {
        this.removed = true;
    }

    int slot() {
        return this.slot;
    }

    void setSlot(int slot) {
        this.slot = slot;
    }

    Presence presence() {
        return this.presence;
    }

    /** Takes a broadcast about this entity; false when it has to go to each watcher itself. */
    public boolean capture(Packet<?> packet) {
        EntitySlice slice = this.collecting;
        if (slice != null) {
            return slice.append(packet);
        }

        if (this.presence == Presence.QUEUED) {
            this.keep(packet);
        }
        return false;
    }

    /** Except for where it was: it appears where it is when the tick ends. */
    private synchronized void keep(Packet<?> packet) {
        if (packet instanceof MovementPacket<?> || packet instanceof ClientboundTeleportEntityPacket) {
            return;
        }

        if (this.kept == null) {
            this.kept = new ArrayList<>();
        }
        this.kept.add(packet);
    }

    /**
     * Whether players would miss something if this entity, already gone, never appeared: an explosion, an orb's sound.
     */
    boolean leftTraces() {
        return this.kept != null && !(this.entity() instanceof ServerPlayer);
    }

    void appear() {
        this.presence = Presence.APPEARING;
    }

    void appeared() {
        this.presence = Presence.KNOWN;
        this.kept = null;
    }

    /** Since its changes were collected last. */
    boolean hasMoved() {
        return this.entity().position() != this.position;
    }

    /** Has the entity's changes since the last time broadcast into {@code slice}. */
    void collect(EntitySlice slice) {
        this.position = this.entity().position();
        this.collecting = slice;
        try {
            this.tracker.serverEntity.sendChanges();
        } catch (Throwable failure) {
            throw this.failed(failure);
        } finally {
            this.collecting = null;
        }
    }

    /** What makes this entity appear, the same for everyone it appears to in this tick. For the players' tasks. */
    Spawn spawn(ServerPlayer player, FrameFormat format) {
        Spawn current = this.spawn;
        if (current != null && current.tick == this.level.getServer().getTickCount()) {
            return current;
        }
        return this.makeSpawn(player, format);
    }

    private synchronized Spawn makeSpawn(ServerPlayer player, FrameFormat format) {
        int tick = this.level.getServer().getTickCount();
        Spawn current = this.spawn;
        // Another player's task was faster.
        if (current != null && current.tick == tick) {
            return current;
        }

        List<Packet<?>> packets = new ArrayList<>();
        packets.add(this.pairingData(player));
        if (this.kept != null) {
            packets.addAll(this.kept);
        }

        ByteBuf out = Unpooled.buffer(MIN_SPAWN_BYTES);
        FrameEncoder encoder = FrameEncoder.get();
        int encoded = encoder.forEverybody(() -> {
            int count = 0;
            while (count < packets.size() && encoder.encode(packets.get(count), format, out)) {
                count++;
            }
            return count;
        });
        Spawn made = new Spawn(tick, ByteBufUtil.getBytes(out), packets.subList(encoded, packets.size()));
        this.spawn = made;
        return made;
    }

    /** What the entity looks like now. */
    private Packet<?> pairingData(ServerPlayer player) {
        try {
            // An entity nobody watches is not collected, so its state on the wire is out of date. Players always are.
            if (this.tracker.seenBy.isEmpty() && !(this.entity() instanceof ServerPlayer)) {
                this.resync();
            }

            List<Packet<? super ClientGamePacketListener>> state = new ArrayList<>();
            this.tracker.serverEntity.sendPairingData(player, state::add);
            return new ClientboundBundlePacket(state);
        } catch (Throwable failure) {
            throw this.failed(failure);
        }
    }

    /** Brings the state vanilla remembers sending up to date. Nobody watches the entity, so nothing goes out. */
    private void resync() {
        ServerEntity state = this.tracker.serverEntity;
        this.entity().syncPosition = true;
        this.entity().needsSync = true;
        state.teleportDelay = FORCE_TELEPORT;
        state.sendChanges();
    }

    /**
     * On the server thread, once the frames of its {@link #spawn} are on their way to {@code player}: does what vanilla
     * does then.
     */
    void show(ServerPlayer player) {
        Entity entity = this.entity();
        Spawn spawn = this.spawn;
        if (spawn == null) {
            throw new IllegalStateException(entity + " appears without a spawn");
        }

        ServerGamePacketListenerImpl connection = player.connection;
        for (Packet<?> packet : spawn.rest) {
            connection.send(packet);
        }
        if (!this.tracker.seenBy.add(connection)) {
            return;
        }

        entity.startSeenByPlayer(player);
        EntityTrackingEvents.START_TRACKING.invoker().onStartTracking(entity, player);
        // Vanilla sends both only when the player starts to watch or to ride, and a client without the entity ignores
        // them.
        if (player.getCamera() == entity) {
            connection.send(new ClientboundSetCameraPacket(entity));
        }
        if (player.getVehicle() == entity && entity instanceof LivingEntity vehicle) {
            this.level.getServer().getPlayerList().sendActiveEffects(vehicle, connection);
        }

        LevelDebugSynchronizers debug = this.level.debugSynchronizers();
        if (debug.sleeping) {
            return;
        }
        if (this.tracker.seenBy.size() == 1) {
            debug.registerEntity(entity);
        }
        debug.startTrackingEntity(player, entity);
    }

    /** On the server thread, before {@code player}'s client hears of the removal: ends what {@link #show} started. */
    void hide(ServerPlayer player) {
        if (!this.tracker.seenBy.remove(player.connection)) {
            return;
        }

        Entity entity = this.entity();
        EntityTrackingEvents.STOP_TRACKING.invoker().onStopTracking(entity, player);
        entity.stopSeenByPlayer(player);
        LevelDebugSynchronizers debug = this.level.debugSynchronizers();
        if (this.tracker.seenBy.isEmpty() && !debug.sleeping) {
            debug.dropEntity(entity);
        }
    }

    private ReportedException failed(Throwable failure) {
        CrashReport report = CrashReport.forThrowable(failure, "Tracking entity");
        this.entity().fillCrashReportCategory(report.addCategory("Entity being tracked"));
        return LevelCrash.of(this.level, new ReportedException(report));
    }
}
