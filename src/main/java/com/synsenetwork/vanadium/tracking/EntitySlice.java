package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.network.FrameEncoder;
import com.synsenetwork.vanadium.network.FrameFormat;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.NewMinecartBehavior;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/**
 * Up to 64 entities whose changes are collected by one task into one buffer, in slot order: a player who sees
 * neighbouring slots gets their frames with one copy. A {@code long} has one bit for each slot.
 */
public final class EntitySlice implements Runnable {
    /** In blocks. Vanilla looks again only when one of the two enters another section, which has the same effect. */
    public static final int MARGIN = 16;

    static final int SIZE = 64;
    private static final int MIN_BYTES = 1 << 12;

    private final ServerLevel level;
    private final FrameFormat format;
    private final DistanceManager tickets;
    private final @Nullable TrackedState[] entities = new TrackedState[SIZE];

    /** Slots with an entity in the level, and those that wait for the views to let go of a removed one. */
    private long occupied;
    private long retiring;

    /** Occupied slots whose entity is a player. */
    private long players;

    /** Where the entities were when their changes were collected, and from how many blocks away they are visible. */
    private final int[] x = new int[SIZE];
    private final int[] z = new int[SIZE];
    private final int[] range = new int[SIZE];

    /** The area all of them are in, and the shortest range. */
    private int minX;
    private int maxX;
    private int minZ;
    private int maxZ;
    private int minRange;

    /** What changed about them, where each slot's frames end, and the slots that have any. */
    private final ByteBuf frames = Unpooled.buffer(MIN_BYTES);
    private final int[] ends = new int[SIZE];
    private long filled;

    EntitySlice(ServerLevel level, FrameFormat format) {
        this.level = level;
        this.format = format;
        this.tickets = level.getChunkSource().chunkMap.getDistanceManager();
    }

    boolean hasEntities() {
        return this.occupied != 0;
    }

    boolean hasFreeSlot() {
        return (this.occupied | this.retiring) != -1L;
    }

    /** Puts {@code tracked} into the lowest free slot and returns that. */
    int assign(TrackedState tracked) {
        int index = Long.numberOfTrailingZeros(~(this.occupied | this.retiring));
        this.entities[index] = tracked;
        this.occupied |= 1L << index;
        if (tracked.entity() instanceof ServerPlayer) {
            this.players |= 1L << index;
        }
        return index;
    }

    /** The slot's entity has left the level. */
    void retire(int index) {
        this.occupied &= ~(1L << index);
        this.players &= ~(1L << index);
        this.retiring |= 1L << index;
    }

    /** No view knows the entity of this retired slot any more. */
    void free(int index) {
        this.entities[index] = null;
        this.retiring &= ~(1L << index);
    }

    /** What is in slot {@code index}, which is occupied or retired. */
    TrackedState get(int index) {
        TrackedState tracked = this.entities[index];
        if (tracked == null) {
            throw new IllegalStateException("a used slot without an entity");
        }
        return tracked;
    }

    @Override
    public void run() {
        FrameEncoder.get().forEverybody(() -> {
            this.collect();
            return null;
        });
    }

    private void collect() {
        this.frames.clear();
        this.filled = 0;
        this.minX = Integer.MAX_VALUE;
        this.maxX = Integer.MIN_VALUE;
        this.minZ = Integer.MAX_VALUE;
        this.maxZ = Integer.MIN_VALUE;
        this.minRange = Integer.MAX_VALUE;

        for (int index = 0; index < SIZE; index++) {
            if ((this.occupied & (1L << index)) != 0) {
                this.collect(index, this.get(index));
            }
            this.ends[index] = this.frames.writerIndex();
            if (this.ends[index] > this.start(index)) {
                this.filled |= 1L << index;
            }
        }
    }

    private void collect(int index, TrackedState tracked) {
        Entity entity = tracked.entity();
        ChunkMap.TrackedEntity tracker = tracked.tracker();
        this.locate(index, entity, tracker);

        // A player hears about its own changes even when nobody watches.
        if (tracker.seenBy.isEmpty() && !(entity instanceof ServerPlayer)) {
            // Only sendChanges empties the list of steps that such a minecart keeps for its watchers.
            if (entity instanceof AbstractMinecart minecart
                    && minecart.getBehavior() instanceof NewMinecartBehavior behavior) {
                behavior.lerpSteps.clear();
            }
            return;
        }

        if (tracked.hasMoved() || entity.needsSync || this.tickets.inEntityTickingRange(this.chunk(index))) {
            tracked.collect(this);
        }
    }

    private void locate(int index, Entity entity, ChunkMap.TrackedEntity tracker) {
        BlockPos block = entity.blockPosition();
        // Vanilla's effective range walks the passengers through a stream, also when there are none.
        int range = entity.isVehicle() ? tracker.getEffectiveRange()
                : this.level.getServer().getScaledTrackingDistance(tracker.range);
        this.x[index] = block.getX();
        this.z[index] = block.getZ();
        this.range[index] = range;

        this.minX = Math.min(this.minX, block.getX());
        this.maxX = Math.max(this.maxX, block.getX());
        this.minZ = Math.min(this.minZ, block.getZ());
        this.maxZ = Math.max(this.maxZ, block.getZ());
        this.minRange = Math.min(this.minRange, range);
    }

    /** Takes a change of the entity that is being collected; false when it cannot be sent as a frame. */
    boolean append(Packet<?> packet) {
        return FrameEncoder.get().encode(packet, this.format, this.frames);
    }

    /** The chunk slot {@code index}'s entity was in when its changes were collected. */
    long chunk(int index) {
        return ChunkPos.pack(this.x[index] >> 4, this.z[index] >> 4);
    }

    /**
     * Slots whose entity a player at {@code from} sees, who gets the chunks in {@code area}; those among {@code known}
     * also when they are a little farther away.
     */
    long inRange(BlockPos from, ChunkTrackingView.Positioned area, long known) {
        if (this.occupied == 0) {
            return 0;
        }

        int sight = area.viewDistance() << 4;
        // In a crowd nearly always all are. A circle of that size around the area's own chunk never leaves the area.
        if (from.getX() >> 4 == area.center().x() && from.getZ() >> 4 == area.center().z()) {
            long width = Math.max(Math.abs(this.minX - from.getX()), Math.abs(this.maxX - from.getX()));
            long depth = Math.max(Math.abs(this.minZ - from.getZ()), Math.abs(this.maxZ - from.getZ()));
            long shortest = Math.min(this.minRange, sight);
            if (width * width + depth * depth <= shortest * shortest) {
                return this.occupied;
            }
        }

        long visible = 0;
        for (long rest = this.occupied; rest != 0; rest &= rest - 1) {
            int index = Long.numberOfTrailingZeros(rest);
            long dx = this.x[index] - from.getX();
            long dz = this.z[index] - from.getZ();
            int margin = (known & (1L << index)) != 0 ? MARGIN : 0;
            long reach = Math.min(this.range[index], sight) + margin;
            if (dx * dx + dz * dz <= reach * reach && area.contains(this.x[index] >> 4, this.z[index] >> 4)) {
                visible |= 1L << index;
            }
        }
        return visible;
    }

    /**
     * Players among {@code slots} that {@code player} must not see: itself, and spectators. Any other entity only asks
     * once, when it appears.
     */
    long playersHiddenFrom(ServerPlayer player, long slots) {
        long hidden = 0;
        for (long rest = this.players & slots; rest != 0; rest &= rest - 1) {
            int index = Long.numberOfTrailingZeros(rest);
            Entity other = this.get(index).entity();
            if (other == player || !other.broadcastToPlayer(player)) {
                hidden |= 1L << index;
            }
        }
        return hidden;
    }

    /** Appends the frames of {@code slots}, one copy per run of neighbours. Slots without frames do not end a run. */
    void copyFrames(long slots, ByteBuf out) {
        long rest = slots & this.filled;
        long passable = slots | ~this.filled;
        while (rest != 0) {
            int first = Long.numberOfTrailingZeros(rest);
            int end = first + Long.numberOfTrailingZeros(~(passable >>> first));
            int from = this.start(first);
            out.writeBytes(this.frames, from, this.ends[end - 1] - from);
            rest = end >= SIZE ? 0 : rest & (-1L << end);
        }
    }

    private int start(int index) {
        return index == 0 ? 0 : this.ends[index - 1];
    }
}
