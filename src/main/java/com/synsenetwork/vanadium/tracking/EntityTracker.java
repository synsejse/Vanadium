package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.network.ConnectionAccess;
import com.synsenetwork.vanadium.network.FrameEncoder;
import com.synsenetwork.vanadium.network.FrameFormat;
import com.synsenetwork.vanadium.network.Outbox;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * One level's entity tracking: which player sees which entity, and what the players are told about it. Replaces the
 * scans in {@code ChunkMap.tick}, {@code move}, {@code addEntity} and {@code removeEntity}.
 *
 * <p>Every tick ends with two flat waves ({@link TrackingStage}):
 * <ol>
 * <li>Each {@link EntitySlice} of 64 entities notes where they are and has the changes of every watched one
 * ({@code ServerEntity.sendChanges}) encoded once.
 * <li>Each player's {@link View} tests every entity against the player, spawns what came into range, removes what left,
 * and copies the frames of all others it sees into one buffer for the player's outbox.
 * </ol>
 * Then the server thread updates the watchers ({@code seenBy}) and calls what vanilla and mods have to do when a player
 * starts or stops to see an entity: the views have only noted it.
 *
 * <p>Between ticks nothing is kept up to date: entities that come and go are only queued, and a player gets a new one
 * when the tick ends. Nothing about it is lost. What is broadcast before follows its spawn
 * ({@link TrackedState#capture}), its sounds play where it is, and one that is gone again by then still appears for a
 * tick if anything was broadcast about it.
 *
 * <p>An entity appears within vanilla's range, and disappears {@link EntitySlice#MARGIN} blocks farther, so that it
 * does not flicker at the border. {@code broadcastToPlayer} is asked when an entity appears, and about players in every
 * tick. Vanilla's own {@code updatePlayer}, {@code addPairing} and {@code removePairing} are never called.
 */
public final class EntityTracker {
    private static final int SLICE_SHIFT = 6;
    private static final int SLICE_MASK = EntitySlice.SIZE - 1;
    private static final int SPARE_SLICES = 4;
    private static final int MIN_OUTPUT = 1 << 10;

    /** What one player sees. Its task is the only one to touch it while the waves run. */
    private final class View implements Runnable {
        private final ServerPlayer player;
        private final LocatorBar.Receiver waypoints;

        /** One word per slice: the slots whose entities the player's client has, and those it should see. */
        private long[] known = new long[0];
        private long[] visible = new long[0];

        /**
         * What appeared and disappeared in this tick, until {@link #finish} has told everyone else. Then the frames
         * wait for it, too.
         */
        private final List<TrackedState> arrived = new ArrayList<>();
        private final List<TrackedState> departed = new ArrayList<>();
        private @Nullable ByteBuf held;

        /** What a tick's frames will probably need, in bytes. */
        private int capacity = MIN_OUTPUT;

        private View(ServerPlayer player) {
            this.player = player;
            this.waypoints = new LocatorBar.Receiver(EntityTracker.this.locatorBar(), player);
        }

        @Override
        public void run() {
            ChunkTrackingView.Positioned area =
                    this.player.getChunkTrackingView() instanceof ChunkTrackingView.Positioned positioned
                            ? positioned : null;
            this.look(area);

            ByteBuf out = ByteBufAllocator.DEFAULT.directBuffer(this.capacity);
            // Before any spawn: a respawned player's new entity has the id of the old one.
            this.writeRemovals(out);
            this.writeEntities(out);
            this.waypoints.update(area, out);
            this.capacity = Math.max(MIN_OUTPUT, out.readableBytes() + out.readableBytes() / 8);

            if (this.arrived.isEmpty() && this.departed.isEmpty()) {
                this.send(out);
            } else {
                this.held = out;
            }
        }

        /** Finds out what the player should see now, and lets go of everything else. */
        private void look(ChunkTrackingView.@Nullable Positioned area) {
            List<EntitySlice> slices = EntityTracker.this.slices;
            if (this.known.length < slices.size()) {
                this.known = Arrays.copyOf(this.known, slices.size() + SPARE_SLICES);
                this.visible = new long[this.known.length];
            }

            BlockPos from = this.player.blockPosition();
            for (int i = 0; i < slices.size(); i++) {
                EntitySlice slice = slices.get(i);
                long seen = area == null ? 0 : slice.inRange(from, area, this.known[i]);
                seen &= ~slice.playersHiddenFrom(this.player, seen);
                this.leave(slice, this.known[i] & ~seen);
                this.known[i] &= seen;
                this.visible[i] = seen;
            }
        }

        private void leave(EntitySlice slice, long slots) {
            for (long rest = slots; rest != 0; rest &= rest - 1) {
                this.departed.add(slice.get(Long.numberOfTrailingZeros(rest)));
            }
        }

        private void writeRemovals(ByteBuf out) {
            if (this.departed.isEmpty()) {
                return;
            }

            IntList ids = new IntArrayList(this.departed.size());
            for (TrackedState tracked : this.departed) {
                ids.add(tracked.entity().getId());
            }
            FrameEncoder.get().append(new ClientboundRemoveEntitiesPacket(ids), EntityTracker.this.format, out);
        }

        /** What changed about the entities that the client has, and the spawns of those that it should see as well. */
        private void writeEntities(ByteBuf out) {
            List<EntitySlice> slices = EntityTracker.this.slices;
            for (int turn = 0; turn < slices.size(); turn++) {
                // Each task begins elsewhere: those that meet at an entity just added wait until one has encoded its
                // spawn.
                int i = (turn + this.player.getId()) % slices.size();
                EntitySlice slice = slices.get(i);
                slice.copyFrames(this.known[i], out);
                for (long rest = this.visible[i] & ~this.known[i]; rest != 0; rest &= rest - 1) {
                    int index = Long.numberOfTrailingZeros(rest);
                    TrackedState tracked = slice.get(index);
                    // The client drops an entity in a chunk it does not have yet.
                    if (this.player.connection.chunkSender.isPending(slice.chunk(index))
                            || !tracked.entity().broadcastToPlayer(this.player)) {
                        continue;
                    }

                    out.writeBytes(tracked.spawn(this.player, EntityTracker.this.format).frames());
                    this.arrived.add(tracked);
                    this.known[i] |= 1L << index;
                }
            }
        }

        /**
         * On the server thread, after the wave: in vanilla's order, what happens when entities disappear, this tick's
         * frames, and what happens when entities appear. What it calls may have this player leave, and so
         * {@link #close} call it again: nothing is done twice.
         */
        private void finish() {
            while (!this.departed.isEmpty()) {
                this.departed.removeLast().hide(this.player);
            }

            ByteBuf out = this.held;
            this.held = null;
            if (out != null) {
                this.send(out);
            }
            if (this.arrived.isEmpty()) {
                return;
            }

            while (!this.arrived.isEmpty()) {
                this.arrived.removeLast().show(this.player);
            }
            Outbox outbox = this.outbox();
            if (outbox != null) {
                outbox.flush();
            }
        }

        private void send(ByteBuf out) {
            Outbox outbox = this.outbox();
            if (outbox == null || !out.isReadable()) {
                out.release();
                return;
            }

            outbox.sendFrames(out, EntityTracker.this.format.threshold());
            outbox.flush();
        }

        private @Nullable Outbox outbox() {
            return ((ConnectionAccess) this.player.connection.connection).vanadium$outbox();
        }

        /** The player leaves the level; its client may stay in it, as after a death. */
        private void close() {
            this.finish();
            List<EntitySlice> slices = EntityTracker.this.slices;
            for (int i = 0; i < Math.min(this.known.length, slices.size()); i++) {
                this.leave(slices.get(i), this.known[i]);
            }

            ByteBuf out = ByteBufAllocator.DEFAULT.directBuffer(MIN_OUTPUT);
            this.writeRemovals(out);
            this.waypoints.clear(out);
            this.held = out;
            this.finish();
        }
    }

    private final ServerLevel level;
    private final FrameFormat format;
    private final Queue<TrackedState> added = new ConcurrentLinkedQueue<>();
    private final Queue<TrackedState> removed = new ConcurrentLinkedQueue<>();
    private final List<EntitySlice> slices = new ArrayList<>();
    private final List<View> views = new ArrayList<>();

    /**
     * Those the coming waves show for the first time, and of these the ones that are already gone: they leave in the
     * next tick.
     */
    private final List<TrackedState> appearing = new ArrayList<>();
    private final List<TrackedState> passing = new ArrayList<>();

    /** Slots whose entity is gone, free again once every view has let go of it. */
    private final List<TrackedState> retired = new ArrayList<>();

    public EntityTracker(ServerLevel level) {
        this.level = level;
        this.format = FrameFormat.ofPlayers(level.getServer());
    }

    /** Not a field: the level makes it later than its chunk map, which makes this tracker. */
    private LocatorBar locatorBar() {
        return ((LocatorBarAccess) this.level.getWaypointManager()).vanadium$locatorBar();
    }

    /** From any thread; a player only from the server thread. */
    public void add(TrackedState tracked) {
        this.added.add(tracked);
        if (tracked.entity() instanceof ServerPlayer player) {
            this.views.add(new View(player));
        }
    }

    /** From any thread; a player only from the server thread. */
    public void remove(TrackedState tracked) {
        tracked.markRemoved();
        this.removed.add(tracked);
        if (!(tracked.entity() instanceof ServerPlayer player)) {
            return;
        }

        for (int i = 0; i < this.views.size(); i++) {
            if (this.views.get(i).player == player) {
                this.views.remove(i).close();
                return;
            }
        }
    }

    /** Whether the clients do not have {@code entity} yet, which has been in the level since this tick. Any thread. */
    public boolean isNew(Entity entity) {
        ChunkMap.TrackedEntity tracker = this.level.getChunkSource().chunkMap.entityMap.get(entity.getId());
        return tracker != null
                && ((TrackedEntityAccess) tracker).vanadium$trackedState().presence() == TrackedState.Presence.QUEUED;
    }

    /** Queues this tick's work. Between the two waves and until {@link #finish}, nothing may add or remove a player. */
    void prepare(List<Runnable> entityTasks, List<Runnable> playerTasks) {
        this.takeAdded();
        this.retireRemoved();
        LocatorBar locatorBar = this.locatorBar();
        locatorBar.prepare(this.level, this.format);
        if (this.views.isEmpty()) {
            return;
        }

        entityTasks.add(locatorBar);
        for (EntitySlice slice : this.slices) {
            if (slice.hasEntities()) {
                entityTasks.add(slice);
            }
        }
        playerTasks.addAll(this.views);
    }

    private void takeAdded() {
        for (TrackedState tracked = this.added.poll(); tracked != null; tracked = this.added.poll()) {
            if (tracked.isRemoved() && !tracked.leftTraces()) {
                continue;
            }

            this.assignSlot(tracked);
            tracked.appear();
            this.appearing.add(tracked);
        }
    }

    /** The lowest free slot, which keeps the slices in use full. */
    private void assignSlot(TrackedState tracked) {
        int index = 0;
        while (index < this.slices.size() && !this.slices.get(index).hasFreeSlot()) {
            index++;
        }
        if (index == this.slices.size()) {
            this.slices.add(new EntitySlice(this.level, this.format));
        }
        tracked.setSlot((index << SLICE_SHIFT) | this.slices.get(index).assign(tracked));
    }

    private void retireRemoved() {
        for (TrackedState tracked = this.removed.poll(); tracked != null; tracked = this.removed.poll()) {
            if (tracked.slot() < 0) {
                continue;
            }
            if (tracked.presence() == TrackedState.Presence.APPEARING) {
                this.passing.add(tracked);
                continue;
            }

            this.slices.get(tracked.slot() >> SLICE_SHIFT).retire(tracked.slot() & SLICE_MASK);
            this.retired.add(tracked);
        }
    }

    /** After both waves. Not after one that failed: a view may still know an entity whose slot this would free. */
    void finish() {
        // What it calls may have players join or leave the level.
        for (View view : List.copyOf(this.views)) {
            view.finish();
        }

        for (TrackedState tracked : this.retired) {
            this.slices.get(tracked.slot() >> SLICE_SHIFT).free(tracked.slot() & SLICE_MASK);
            tracked.setSlot(-1);
        }
        this.retired.clear();

        for (TrackedState tracked : this.appearing) {
            tracked.appeared();
        }
        this.appearing.clear();
        this.removed.addAll(this.passing);
        this.passing.clear();
        this.locatorBar().finish();
    }
}
