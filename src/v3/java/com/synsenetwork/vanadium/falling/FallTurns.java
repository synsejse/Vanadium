package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.LivePoses;
import com.synsenetwork.vanadium.drop.OrdinaryDrops;
import com.synsenetwork.vanadium.drop.SolidEntities;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The falling sand, red sand and gravel of one level that have turns of their own while they are in free air. How they
 * fall is worked out on workers, whether or not the server thread gets anywhere. In each of its ticks the vanilla
 * entity is given the newest published state, if nothing has come in its way in the live level meanwhile.
 *
 * <p>The vanilla entity stays the truth, and the save has it as it is. A turn ends before the first tick in which the
 * block would meet something or its time is over, and vanilla does that tick. So vanilla alone removes the original
 * block, places the fallen one or drops it, and each happens once. If anything else moves or pushes the entity or sets
 * its time, its turns end with what they haven't given it yet, and vanilla ticks it in the same tick.
 *
 * <p>One per level, which closes it. Server thread, except where it says otherwise.
 */
public final class FallTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** A block gets its own turns in this tick of a suitable state. Its terrain is copied before. */
    private static final int SETTLING_TICKS = 2;
    /** The same after it came to something that only vanilla can do, and would probably come to it again. */
    private static final int REST_TICKS = 20;

    /** Terrain so far below a block is asked for before its turns come there, in blocks. */
    private static final double PREPARED_DEPTH = 16.0;

    /** Vanilla's: overlaps up to this size don't count, in blocks. */
    private static final double TOLERANCE = 1.0E-7;

    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final TurnPool pool;
    private final FallSimulation simulation;
    private final PublishedFalls published;
    private final SolidEntities solids;
    private final LivePoses poses;

    /** By entity id. */
    private final Int2ObjectOpenHashMap<AdoptedFall> adopted = new Int2ObjectOpenHashMap<>();

    /** By entity id, for how many ticks a block has been suitable; below 0 while it rests. */
    private final Int2IntOpenHashMap settling = new Int2IntOpenHashMap();

    /** The game time of the last tick in which a falling block asked. */
    private long tickTime = Long.MIN_VALUE;

    private long adoptions;
    private long installed;
    private long obstructed;
    private long disturbed;
    private boolean warnedOfFullPool;
    private boolean closed;

    /** Before the level ticks, once the data packs are loaded. */
    public FallTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.level = level;
        this.columns = columns;
        this.pool = server.turns();
        this.simulation = new FallSimulation(server.publications(), this.pool.workerCount(), server.clock(),
                server::requireRunning, columns::view, FallBlocks.ofRegisteredBlocks(), level.getMinY(),
                level.getMaxY());
        this.published = new PublishedFalls(server.publications(), server.hostPublisher(), columns.dimension());
        this.solids = new SolidEntities(level);
        this.poses = new LivePoses(level, columns, server.publications());
    }

    /**
     * In place of {@code ServerLevel.tickNonPassenger} for an entity, before its {@code commonTick}. Returns whether
     * the tick is done; if not, vanilla has to do all of it.
     */
    public boolean tick(Entity entity) {
        // By exact class: a mod's falling block may do more.
        if (this.closed || entity.getClass() != FallingBlockEntity.class) {
            return false;
        }

        FallingBlockEntity block = (FallingBlockEntity) entity;
        this.beginTick();
        AdoptedFall known = this.adopted.get(block.getId());
        if (known == null) {
            return this.adoptIfSettled(block);
        }

        FallState state = known.state();
        if (known.wasChanged()) {
            this.disturbed++;
            this.end(known, 0);
            return false;
        }
        if (state == null || this.missedTicks(known) || !this.isSuitable(block) || !this.keepsRange(known)) {
            this.end(known, 0);
            return false;
        }
        if (known.has(state)) {
            if (state.handedBack()) {
                this.end(known, -REST_TICKS);
                return false;
            }
        } else if (!this.isWayFree(block, state)) {
            this.obstructed++;
            this.end(known, -REST_TICKS);
            return false;
        }

        // A block that is given something in this tick doesn't get vanilla's on top. That one begins with the next.
        this.follow(known, state);
        return true;
    }

    /** Finds out anew what all falling blocks of a tick share. Does nothing for all but the first of a tick. */
    private void beginTick() {
        long time = this.level.getGameTime();
        if (time != this.tickTime) {
            this.tickTime = time;
            this.solids.clear();
            this.published.retryRetirements();
        }
    }

    /**
     * Ends the turns of an entity that the level no longer ticks: it is unloaded, removed, taken along by another or
     * out of entity-ticking range. The vanilla entity stays as it is, so this may be called from the level's entity
     * callbacks. Does nothing for others.
     */
    public void remove(Entity entity) {
        if (this.closed || !(entity instanceof FallingBlockEntity)) {
            return;
        }
        AdoptedFall known = this.adopted.get(entity.getId());
        if (known != null && known.block == entity) {
            this.end(known, 0);
        }
        this.settling.remove(entity.getId());
    }

    /**
     * After the server has reloaded its tags. What the turns have worked out with the old ones reaches no live block:
     * all of them end, also one under way, and vanilla goes on from the live entities until they get others.
     */
    public void reloadMaterials() {
        if (this.closed) {
            return;
        }

        // First, so that no block gets turns with the old ones.
        this.simulation.setBlocks(FallBlocks.ofRegisteredBlocks());
        for (AdoptedFall known : List.copyOf(this.adopted.values())) {
            this.end(known, 0);
        }
        // What blocks rest from may be gone with the old tags.
        this.settling.clear();
    }

    /**
     * Before the level is saved for the last time. The vanilla entities have all their state as of their last tick, so
     * what the turns have worked out since is dropped. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        // What is published goes with the server, whose publisher may be of no use any more.
        for (AdoptedFall known : this.adopted.values()) {
            known.handle.retire();
        }
        this.adopted.clear();
        this.settling.clear();
        this.solids.clear();
    }

    public FallProgress progress() {
        return new FallProgress(this.adoptions, this.installed, this.obstructed, this.disturbed);
    }

    /** For tests: what the turns of a falling block look like, or null if vanilla ticks it. */
    @Nullable AdoptedFall adopted(Entity entity) {
        return this.adopted.get(entity.getId());
    }

    /** For tests, from any thread: every turn of this level that begins from now on passes this gate. */
    public void setGate(FallGate gate) {
        this.simulation.setGate(gate);
    }

    /** Whether the entity is in a state that its turns know. The blocks around it are the turns' matter. */
    private boolean isSuitable(FallingBlockEntity block) {
        BlockState state = block.getBlockState();
        boolean isOrdinary = state.is(Blocks.SAND) || state.is(Blocks.RED_SAND) || state.is(Blocks.GRAVEL);
        // The box between two poses covers the whole path on descent, but could miss the top of an arc.
        // Vanilla counts the portal cooldown down in the entity's own tick.
        return isOrdinary && block.getDeltaMovement().y <= 0.0 && !block.onGround() && !block.isOnPortalCooldown()
                && !block.forceTickAfterTeleportToDuplicate
                && OrdinaryDrops.movesFreely(this.level.getWorldBorder(), block);
    }

    /** Gives a block its own turns after enough ticks in a suitable state. Returns whether its tick is done. */
    private boolean adoptIfSettled(FallingBlockEntity block) {
        int settled = this.settling.get(block.getId()) + 1;
        if (settled <= 0) {
            this.settling.put(block.getId(), settled);
            return false;
        }
        if (!this.isSuitable(block)) {
            this.settling.remove(block.getId());
            return false;
        }
        if (settled < SETTLING_TICKS) {
            this.settling.put(block.getId(), settled);
            this.prepareBelow(block);
            return false;
        }
        if (this.solids.areIn(DropRange.around(block.getBoundingBox()).region(), block)) {
            return false;
        }

        // The last one of vanilla's. The turns go on from what it leaves behind, in the slot after this one.
        block.commonTick();
        block.tick();
        if (!this.isGone(block) && this.isSuitable(block)) {
            this.adopt(block);
        }
        return true;
    }

    private void adopt(FallingBlockEntity block) {
        FallState state = FallState.adopted(OrdinaryDrops.sizeOf(block), OrdinaryDrops.poseOf(block), block.time,
                this.simulation.clock().slot());
        FallTurn turn = this.published.create(this.simulation, block.getUUID(), state,
                DropRange.around(block.getBoundingBox()));
        if (turn == null) {
            return;
        }

        int home = (HashCommon.mix(block.getId()) >>> 1) % this.pool.workerCount();
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            this.published.retire(turn);
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("There are too many falling blocks for Vanadium to simulate: "
                        + "Minecraft ticks the others itself");
            }
            return;
        }

        this.settling.remove(block.getId());
        this.adopted.put(block.getId(), new AdoptedFall(block, turn, handle, this.level.getGameTime()));
        this.adoptions++;
        handle.signal();
    }

    /** Lets the block go further if it has come far. False if something solid is too near for its turns. */
    private boolean keepsRange(AdoptedFall known) {
        DropRange range = known.turn.range().movedWith(known.block.getBoundingBox());
        if (this.solids.areIn(range.region(), known.block)) {
            return false;
        }
        if (range != known.turn.range()) {
            this.prepareBelow(known.block);
            known.turn.setRange(range);
        }
        return true;
    }

    private void prepareBelow(FallingBlockEntity block) {
        this.columns.prepare(block.getBoundingBox().expandTowards(0.0, -PREPARED_DEPTH, 0.0));
    }

    /**
     * Whether the block still gets to its published place through the live level. Its turns may be several ticks ahead,
     * and a block that was placed behind them stops it all the same. Loads nothing.
     */
    private boolean isWayFree(FallingBlockEntity block, FallState state) {
        AABB way = block.getBoundingBox().minmax(state.size().box(state.pose().position()));
        int bottom = Mth.floor(way.minY);
        FallBlocks blocks = this.simulation.blocks();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = Mth.floor(way.minX); x <= Mth.floor(way.maxX); x++) {
            for (int z = Mth.floor(way.minZ); z <= Mth.floor(way.maxZ); z++) {
                LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(x),
                        SectionPos.blockToSectionCoord(z));
                if (chunk == null) {
                    return false;
                }
                if (blocks.slows(Block.getId(chunk.getBlockState(pos.set(x, bottom - 1, z))))) {
                    return false;
                }
                for (int y = bottom; y <= Mth.floor(way.maxY); y++) {
                    if (!blocks.isPassable(Block.getId(chunk.getBlockState(pos.set(x, y, z))))) {
                        return false;
                    }
                }
            }
        }
        // Also what reaches there from beside the way, such as a block that a piston moves.
        return this.level.noCollision(block, way.deflate(TOLERANCE));
    }

    /** A tick of the vanilla entity, whose motion and time are already published. */
    private void follow(AdoptedFall known, FallState state) {
        FallingBlockEntity block = known.block;
        known.lastTick = this.level.getGameTime();
        Vec3 from = block.position();
        block.commonTick();

        // Where a turn isn't done the block stays as it was given last.
        if (!known.has(state)) {
            this.installed++;
            // May end the turns, if nothing ticks there. The entity gets the rest of its state all the same.
            this.poses.install(block, state.pose(), null);
            block.time = state.time();
            block.setRequiresPrecisePosition(false);
            known.noteGiven();
        }
        if (!this.isGone(block)) {
            block.applyEffectsFromBlocks(from, block.position());
        }
    }

    /**
     * Vanilla goes on from where the live entity is.
     *
     * @param settled for how many ticks it counts as suitable, below 0 to let it rest
     */
    private void end(AdoptedFall known, int settled) {
        this.adopted.remove(known.block.getId());
        this.settling.put(known.block.getId(), settled);
        known.handle.retire();
        this.published.retire(known.turn);
    }

    /**
     * Whether the level went on without this block, as it does where a chunk is loaded but ticks no entities. Its
     * turns may have gone on, which nobody should see. A server thread that is late misses nothing: the time stands
     * still.
     */
    private boolean missedTicks(AdoptedFall known) {
        return this.level.getGameTime() - known.lastTick > 1;
    }

    private boolean isGone(Entity entity) {
        return entity.isRemoved() || entity.level() != this.level;
    }
}
