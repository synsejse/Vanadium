package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.network.FrameEncoder;
import com.synsenetwork.vanadium.network.FrameFormat;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.Waypoint;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * One level's locator bar: every player is told where each transmitting entity in range is. Vanilla keeps a connection
 * per pair and goes through all of a player's connections, both ways, whenever that player moves: with 100 players that
 * was 36% of the server thread's time ({@code a413ce0}, 2026-12-31).
 *
 * <p>Here every pair is looked at once per tick, by the tasks of the {@link EntityTracker}. First {@link #run} encodes,
 * once for everyone, where the transmitters that moved are now; then each player's {@link Receiver} copies what
 * concerns that player.
 */
public final class LocatorBar implements Runnable {
    /** What a receiver shows of a source: nothing, its block, its chunk, or in which direction it is. */
    private static final byte HIDDEN = 0;
    private static final byte BLOCK = 1;
    private static final byte CHUNK = 2;
    private static final byte ANGLE = 3;

    private static final int SPARE_SLOTS = 16;
    private static final int MIN_FRAME_BYTES = 64;

    /**
     * How far an entity may be from the block its receivers know. A client that has the entity shows its body's
     * position instead while the two are at most three blocks apart, and the body is a few ticks behind the server.
     */
    private static final int SILENT_BLOCKS = 1;

    /** Vanilla's half a degree. */
    private static final float SILENT_ANGLE = 0.008726646F;

    private static final double REALLY_FAR_SQR = Mth.square((double) WaypointTransmitter.REALLY_FAR_DISTANCE);

    /** Its {@code entity} started or changed its looks if it {@code transmits}, and else stopped. */
    private record Change(LivingEntity entity, boolean transmits) {
    }

    /** An entity that transmits, as it was when this tick's changes were collected. */
    private static final class Source {
        private final LivingEntity entity;

        /** Its index in {@link #sources} and in what each {@link Receiver} knows. */
        private final int slot;
        private boolean stopped;

        /** The icon may have changed: everyone needs it again. */
        private boolean restyle = true;

        private boolean transmitting;
        private boolean spectator;
        private Vec3 position = Vec3.ZERO;
        private double range;
        private Waypoint.Icon icon = Waypoint.Icon.NULL;
        private boolean iconChanged;

        /** What receivers get that see the entity's block, and what those get that only see its chunk. */
        private byte[] blockFrame = new byte[0];
        private boolean blockChanged;
        private BlockPos block = BlockPos.ZERO;
        private byte[] chunkFrame = new byte[0];
        private boolean chunkChanged;
        private ChunkPos chunk = ChunkPos.ZERO;

        private Source(LivingEntity entity, int slot) {
            this.entity = entity;
            this.slot = slot;
        }

        private void collect(FrameFormat format) {
            // Vanilla hides an entity until its first tick is over.
            this.transmitting = !this.entity.firstTick;
            this.spectator = this.entity.isSpectator();
            this.position = this.entity.position();
            this.range = this.entity.getAttributeValue(Attributes.WAYPOINT_TRANSMIT_RANGE);
            this.iconChanged = this.restyle;
            this.restyle = false;
            if (this.iconChanged) {
                this.icon = this.entity.waypointIcon().cloneAndAssignStyle(this.entity);
            }

            this.blockChanged = this.iconChanged
                    || this.entity.blockPosition().distManhattan(this.block) > SILENT_BLOCKS;
            if (this.blockChanged) {
                this.block = this.entity.blockPosition();
                this.blockFrame = encode(ClientboundTrackedWaypointPacket.addWaypointPosition(
                        this.entity.getUUID(), this.icon, this.block), format);
            }

            this.chunkChanged = this.iconChanged || !this.entity.chunkPosition().equals(this.chunk);
            if (this.chunkChanged) {
                this.chunk = this.entity.chunkPosition();
                this.chunkFrame = encode(ClientboundTrackedWaypointPacket.addWaypointChunk(
                        this.entity.getUUID(), this.icon, this.chunk), format);
            }
        }

        private static byte[] encode(ClientboundTrackedWaypointPacket packet, FrameFormat format) {
            ByteBuf out = Unpooled.buffer(MIN_FRAME_BYTES);
            FrameEncoder.get().append(packet, format, out);
            return ByteBufUtil.getBytes(out);
        }
    }

    /** What one player's locator bar shows. The player's task is the only one to touch it while the waves run. */
    static final class Receiver {
        private final LocatorBar bar;
        private final ServerPlayer player;

        /** By the source's slot: one of the constants above, and the last angle sent. */
        private byte[] shown = new byte[0];
        private float[] angles = new float[0];

        Receiver(LocatorBar bar, ServerPlayer player) {
            this.bar = bar;
            this.player = player;
        }

        /** Appends what changes for the player, who gets the chunks in {@code area}; null hides everything. */
        void update(ChunkTrackingView.@Nullable Positioned area, ByteBuf out) {
            List<@Nullable Source> sources = this.bar.sources;
            if (this.shown.length < sources.size()) {
                this.shown = Arrays.copyOf(this.shown, sources.size() + SPARE_SLOTS);
                this.angles = Arrays.copyOf(this.angles, this.shown.length);
            }

            // Before anything else: a player who respawned transmits under the same UUID again.
            for (Source source : this.bar.stopped) {
                this.hide(source, out);
            }

            double range = this.bar.enabled ? this.player.getAttributeValue(Attributes.WAYPOINT_RECEIVE_RANGE) : 0.0;
            for (int slot = 0; slot < sources.size(); slot++) {
                Source source = sources.get(slot);
                if (source != null && !source.stopped) {
                    this.show(source, this.choose(source, range, area), out);
                }
            }
        }

        /** By the rules of {@code LivingEntity.makeWaypointConnectionWith}. */
        private byte choose(Source source, double range, ChunkTrackingView.@Nullable Positioned area) {
            if (range <= 0.0 || area == null || !source.transmitting || source.entity == this.player) {
                return HIDDEN;
            }

            double distanceSqr = source.position.distanceToSqr(this.player.position());
            if (!this.player.isSpectator()) {
                double reach = Math.min(source.range, range);
                if (source.spectator || distanceSqr >= reach * reach) {
                    return HIDDEN;
                }
                if (source.entity.isVehicle() && source.entity.hasIndirectPassenger(this.player)) {
                    return HIDDEN;
                }
            }

            if (distanceSqr > REALLY_FAR_SQR) {
                return ANGLE;
            }

            boolean visible = ChunkTrackingView.isInViewDistance(area.center().x(), area.center().z(),
                    area.viewDistance(), source.chunk.x(), source.chunk.z());
            return visible ? BLOCK : CHUNK;
        }

        private void show(Source source, byte next, ByteBuf out) {
            byte before = this.shown[source.slot];
            switch (next) {
                case HIDDEN -> this.hide(source, out);
                case BLOCK -> {
                    if (before != BLOCK || source.blockChanged) {
                        out.writeBytes(source.blockFrame);
                    }
                }
                case CHUNK -> {
                    if (before != CHUNK || source.chunkChanged) {
                        out.writeBytes(source.chunkFrame);
                    }
                }
                case ANGLE -> this.showAngle(source, before != ANGLE || source.iconChanged, out);
                default -> throw new IllegalArgumentException("nothing to show: " + next);
            }
            this.shown[source.slot] = next;
        }

        /** @param again whether the client needs it even if the angle is about the same */
        private void showAngle(Source source, boolean again, ByteBuf out) {
            Vec3 direction = this.player.position().subtract(source.position).rotateClockwise90();
            float angle = (float) Mth.atan2(direction.z(), direction.x());
            if (!again && Math.abs(angle - this.angles[source.slot]) <= SILENT_ANGLE) {
                return;
            }

            this.angles[source.slot] = angle;
            FrameEncoder.get().append(ClientboundTrackedWaypointPacket.addWaypointAzimuth(
                    source.entity.getUUID(), source.icon, angle), this.bar.format, out);
        }

        private void hide(Source source, ByteBuf out) {
            if (this.shown[source.slot] == HIDDEN) {
                return;
            }

            this.shown[source.slot] = HIDDEN;
            FrameEncoder.get().append(ClientboundTrackedWaypointPacket.removeWaypoint(source.entity.getUUID()),
                    this.bar.format, out);
        }

        /** The player leaves the level, but its client keeps the bar. */
        void clear(ByteBuf out) {
            for (int slot = 0; slot < Math.min(this.shown.length, this.bar.sources.size()); slot++) {
                Source source = this.bar.sources.get(slot);
                if (source != null) {
                    this.hide(source, out);
                }
            }
        }
    }

    /** What transmits, for {@code /waypoint list}. */
    private final Set<WaypointTransmitter> transmitters = ConcurrentHashMap.newKeySet();

    /** Transmitters that started, changed their looks or stopped since the last tick, in that order. */
    private final Queue<Change> changes = new ConcurrentLinkedQueue<>();
    private final Map<LivingEntity, Source> sourceOf = new IdentityHashMap<>();

    /** By slot. A stopped source keeps its slot until every receiver has let go of it. */
    private final List<@Nullable Source> sources = new ArrayList<>();
    private final List<Source> stopped = new ArrayList<>();

    /** The level's game rule and how to encode for its players, as of the last {@link #prepare}. */
    private boolean enabled;
    private FrameFormat format;

    public Set<WaypointTransmitter> transmitters() {
        return this.transmitters;
    }

    /**
     * From any thread; also when an entity that transmits already looks different now. Vanilla's transmitters are all
     * living entities; another mod's own kind builds its connections itself, which nothing here calls.
     */
    public void track(WaypointTransmitter transmitter) {
        if (!(transmitter instanceof LivingEntity entity)) {
            Vanadium.LOGGER.warn("The locator bar cannot show {}: it is not a living entity", transmitter);
            return;
        }

        this.transmitters.add(transmitter);
        this.changes.add(new Change(entity, true));
    }

    /** From any thread, for every living entity that leaves the level, whether it transmits or not. */
    public void untrack(WaypointTransmitter transmitter) {
        if (this.transmitters.remove(transmitter)) {
            this.changes.add(new Change((LivingEntity) transmitter, false));
        }
    }

    /** While the bar is off in this {@code level}, receivers let go of everything. */
    void prepare(ServerLevel level, FrameFormat format) {
        this.enabled = level.getGameRules().get(GameRules.LOCATOR_BAR);
        this.format = format;
        for (Change change = this.changes.poll(); change != null; change = this.changes.poll()) {
            Source source = this.sourceOf.get(change.entity);
            if (source == null) {
                if (change.transmits) {
                    this.start(change.entity);
                }
                continue;
            }
            if (change.transmits) {
                source.restyle = true;
                continue;
            }

            this.sourceOf.remove(change.entity);
            source.stopped = true;
            this.stopped.add(source);
        }
    }

    private void start(LivingEntity entity) {
        int slot = this.sources.indexOf(null);
        if (slot < 0) {
            slot = this.sources.size();
            this.sources.add(null);
        }

        Source source = new Source(entity, slot);
        this.sources.set(slot, source);
        this.sourceOf.put(entity, source);
    }

    @Override
    public void run() {
        if (!this.enabled) {
            return;
        }

        for (Source source : this.sources) {
            if (source != null && !source.stopped) {
                source.collect(this.format);
            }
        }
    }

    void finish() {
        for (Source source : this.stopped) {
            this.sources.set(source.slot, null);
        }
        this.stopped.clear();
    }
}
