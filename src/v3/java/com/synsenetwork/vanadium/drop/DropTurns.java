package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.merging.MergeTurns;
import com.synsenetwork.vanadium.mixin.world.entity.EntityMovementsAccessor;
import com.synsenetwork.vanadium.mob.EntityMaintenanceAccess;
import com.synsenetwork.vanadium.mob.SupportAccess;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The items on the ground of one level that have turns of their own ({@link OrdinaryDrops}). How they fall, slide and
 * get older is worked out on workers, whether or not the server thread gets anywhere. In each of its ticks the vanilla
 * item is given the newest published state, and the server thread does what needs the world: effects of blocks, game
 * events, the search for others to merge with, and the removal of an item whose time is over.
 *
 * <p>The vanilla item stays the truth. Players, hoppers and merges take from it as if there were no turns, and the save
 * has it as it is. What lies there is never published. If anything else moves or pushes the item or sets its timers,
 * its turns end with what they haven't given it yet, and vanilla ticks it in the same tick. It gets others soon after.
 *
 * <p>Clients move items by themselves, and vanilla's tracker corrects them from the live item.
 *
 * <p>One per level, which closes it. Server thread, except where it says otherwise.
 */
public final class DropTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** An item gets its own turns in this tick of a suitable state. Its terrain is copied before. */
    private static final int SETTLING_TICKS = 2;
    /** The same after a turn came to something that only vanilla can do, and would probably come to it again. */
    private static final int REST_TICKS = 100;

    /**
     * How far an item goes from where the server thread saw it, in blocks. It is moved after half of it, so that the
     * fastest item still has a whole turn in it.
     */
    private static final double RANGE = 2.0 * DropMotion.MAX_SPEED;

    /** More than a range exceeds the item in it, in blocks. */
    private static final double SEARCH_REACH = 1.5 * RANGE + 1.0;

    /** Terrain so far around an item is asked for before its first turn, in blocks. */
    private static final double PREPARED_DISTANCE = 2.0;

    /** An item looks for others in one of so many ticks, and while it comes from block to block in one of these. */
    private static final int MERGE_INTERVAL = 40;
    private static final int MOVING_MERGE_INTERVAL = 2;

    /** Viewers hear at once of a change of speed by more than this, in square blocks per tick. */
    private static final double SYNC_CHANGE_SQUARED = 0.01;

    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final MergeTurns merges;
    private final TurnPool pool;
    private final DropSimulation simulation;
    private final PublishedDrops published;
    private final SolidEntities solids;

    /** Only read, for whether evidence is current. Empty between two questions. */
    private final Plan plan;
    private final TerrainView terrain;

    /** By entity id. */
    private final Int2ObjectOpenHashMap<AdoptedDrop> adopted = new Int2ObjectOpenHashMap<>();

    /** By entity id, for how many ticks an item has been suitable; below 0 while it rests. */
    private final Int2IntOpenHashMap settling = new Int2IntOpenHashMap();

    /** The level's, from the first tick of an item on. */
    private WorldBorder border;

    /** The game time of the last tick in which an item asked. */
    private long tickTime = Long.MIN_VALUE;

    private long adoptions;
    private long installed;
    private long proven;
    private long disturbed;
    private boolean warnedOfFullPool;
    private boolean closed;

    /**
     * Before the level ticks, once the data packs are loaded.
     *
     * @param merges the level's, which has to see where the items are
     */
    public DropTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns, MergeTurns merges) {
        this.level = level;
        this.columns = columns;
        this.merges = merges;
        this.pool = server.turns();
        this.simulation = new DropSimulation(server.publications(), this.pool.workerCount(), server.clock(),
                server::requireRunning, columns::view, DropBlocks.ofRegisteredBlocks());
        this.published = new PublishedDrops(server.publications(), server.hostPublisher(), columns.dimension());
        this.solids = new SolidEntities(level, SEARCH_REACH);
        this.plan = server.publications().newPlan();
        this.terrain = columns.view(this.plan);
    }

    /**
     * In place of {@code ServerLevel.tickNonPassenger} for an entity, before its {@code commonTick}. Returns whether
     * the tick is done; if not, vanilla has to do all of it.
     */
    public boolean tick(Entity entity) {
        // By exact class: a mod's item may do more.
        if (this.closed || entity.getClass() != ItemEntity.class) {
            return false;
        }

        ItemEntity item = (ItemEntity) entity;
        this.beginTick();
        AdoptedDrop known = this.adopted.get(item.getId());
        if (known == null) {
            return this.adoptIfSettled(item);
        }

        DropState state = known.state();
        if (known.wasChanged()) {
            this.disturbed++;
            this.end(known, 0);
            return false;
        }
        if (state == null || this.missedTicks(known) || !OrdinaryDrops.isSuitable(this.border, item)
                || !this.keepsRange(known)) {
            this.end(known, 0);
            return false;
        }
        if (state.handedBack() && state.ticks() == known.installedTicks) {
            this.end(known, -REST_TICKS);
            return false;
        }

        this.follow(known, state);
        // An item that was given something in this tick doesn't get vanilla's on top. That one begins with the next.
        if (state.handedBack() && this.adopted.get(item.getId()) == known) {
            this.end(known, -REST_TICKS);
        }
        return true;
    }

    /** Finds out anew what all items of a tick share. Does nothing for all but the first item of a tick. */
    private void beginTick() {
        long time = this.level.getGameTime();
        if (time != this.tickTime) {
            this.tickTime = time;
            this.solids.clear();
            this.border = this.level.getWorldBorder();
            this.published.retryRetirements();
        }
    }

    /**
     * Ends the turns of an entity that the level no longer ticks: it is unloaded, removed, taken along by another or
     * out of entity-ticking range. The vanilla item stays as it is, so this may be called from the level's entity
     * callbacks. Does nothing for others.
     */
    public void remove(Entity entity) {
        if (this.closed || !(entity instanceof ItemEntity)) {
            return;
        }
        AdoptedDrop known = this.adopted.get(entity.getId());
        if (known != null && known.item == entity) {
            this.end(known, 0);
        }
        this.settling.remove(entity.getId());
    }

    /**
     * After the server has reloaded its tags. What the turns have worked out with the old ones reaches no live item:
     * all of them end, also one under way, and vanilla goes on from the live items until they get others.
     */
    public void reloadMaterials() {
        if (this.closed) {
            return;
        }

        // First, so that no item gets turns with the old ones.
        this.simulation.setBlocks(DropBlocks.ofRegisteredBlocks());
        for (AdoptedDrop known : List.copyOf(this.adopted.values())) {
            this.end(known, 0);
        }
        // What items rest from may be gone with the old tags.
        this.settling.clear();
    }

    /**
     * Before the level is saved for the last time. The vanilla items have all their state as of their last tick, so
     * what the turns have worked out since is dropped. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        // What is published goes with the server, whose publisher may be of no use any more.
        for (AdoptedDrop known : this.adopted.values()) {
            known.handle.retire();
        }
        this.adopted.clear();
        this.settling.clear();
        this.solids.clear();
    }

    public DropProgress progress() {
        return new DropProgress(this.adoptions, this.installed, this.proven, this.disturbed);
    }

    /** For tests: what the turns of an item look like, or null if vanilla ticks it. */
    @Nullable AdoptedDrop adopted(Entity entity) {
        return this.adopted.get(entity.getId());
    }

    /** For tests, from any thread: every turn of this level that begins from now on passes this gate. */
    public void setGate(DropGate gate) {
        this.simulation.setGate(gate);
    }

    /** Gives an item its own turns after enough ticks in a suitable state. Returns whether its tick is done. */
    private boolean adoptIfSettled(ItemEntity item) {
        int settled = this.settling.get(item.getId()) + 1;
        if (settled <= 0) {
            this.settling.put(item.getId(), settled);
            return false;
        }
        if (!OrdinaryDrops.isSuitable(this.border, item)) {
            this.settling.remove(item.getId());
            return false;
        }
        if (settled < SETTLING_TICKS) {
            this.settling.put(item.getId(), settled);
            this.columns.prepare(item.getBoundingBox().inflate(PREPARED_DISTANCE));
            return false;
        }
        if (this.solids.areIn(rangeAround(item).region(), item)) {
            return false;
        }

        // The last one of vanilla's. The turns go on from what it leaves behind, in the slot after this one.
        item.commonTick();
        item.tick();
        if (!this.isGone(item) && OrdinaryDrops.isSuitable(this.border, item)) {
            this.adopt(item);
        }
        return true;
    }

    private void adopt(ItemEntity item) {
        DropState state = DropState.adopted(OrdinaryDrops.sizeOf(item), OrdinaryDrops.poseOf(item),
                OrdinaryDrops.timersOf(item), item.tickCount + item.getId(), this.simulation.clock().slot());
        DropRange range = rangeAround(item);
        DropTurn turn = this.published.create(this.simulation, item.getUUID(), state, range);
        if (turn == null) {
            return;
        }

        int home = (HashCommon.mix(item.getId()) >>> 1) % this.pool.workerCount();
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            this.published.retire(turn);
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("There are too many items on the ground for Vanadium to simulate: "
                        + "Minecraft ticks the others itself");
            }
            return;
        }

        this.settling.remove(item.getId());
        this.adopted.put(item.getId(),
                new AdoptedDrop(item, turn, handle, range, state.ticks(), this.level.getGameTime()));
        this.adoptions++;
        handle.signal();
    }

    private static DropRange rangeAround(ItemEntity item) {
        return new DropRange(item.getBoundingBox().inflate(RANGE));
    }

    /** Lets the item go further if it has come far. False if something solid is too near for its turns. */
    private boolean keepsRange(AdoptedDrop known) {
        ItemEntity item = known.item;
        AABB region = known.range.region();
        AABB box = item.getBoundingBox();
        // Of boxes of the same size around the same middle.
        double away = Math.max(Math.abs(box.minX - region.minX - RANGE),
                Math.max(Math.abs(box.minY - region.minY - RANGE), Math.abs(box.minZ - region.minZ - RANGE)));
        DropRange range = away > RANGE / 2.0 ? rangeAround(item) : known.range;
        if (this.solids.areIn(range.region(), item)) {
            return false;
        }

        if (range != known.range && this.published.tell(known.turn, range)) {
            known.range = range;
        }
        return true;
    }

    /** A tick of the vanilla item, whose motion and timers are already published. */
    private void follow(AdoptedDrop known, DropState state) {
        ItemEntity item = known.item;
        known.lastTick = this.level.getGameTime();
        Vec3 from = item.position();
        item.commonTick();

        // Where a turn isn't done the item stays as it was given last, which the evidence is about, too.
        DropEvidence evidence = this.currentEvidence(state);
        if (state.ticks() != known.installedTicks) {
            this.installed++;
            this.install(known, state, evidence);
        }
        if (this.isGone(item)) {
            return;
        }

        if (evidence != null && OrdinaryDrops.isRoutine(item)) {
            this.proven++;
            ((EntityMaintenanceAccess) item).vanadium$noteEntityTick();
        } else {
            item.baseTick();
        }
        if (this.isGone(item)) {
            return;
        }

        // Without fire, rain has nothing to put out.
        boolean unaffected = evidence != null && item.getRemainingFireTicks() == 0
                && !this.level.getServer().debugSubscribers()
                        .hasAnySubscriberFor(DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS);
        if (!unaffected) {
            item.applyEffectsFromBlocks(from, item.position());
        }
        if (!this.isGone(item)) {
            this.mergeOrExpire(item, from);
        }
    }

    /** What the turn has found out about the blocks around the item, or null if the server thread has to look. */
    private @Nullable DropEvidence currentEvidence(DropState state) {
        DropEvidence evidence = state.evidence();
        if (evidence == null) {
            return null;
        }
        this.plan.clear();
        boolean isCurrent = evidence.isCurrent(this.terrain);
        this.plan.clear();
        return isCurrent ? evidence : null;
    }

    /** Gives the vanilla item the published state, and the world what comes of it. */
    private void install(AdoptedDrop known, DropState state, @Nullable DropEvidence evidence) {
        ItemEntity item = known.item;
        DropPose pose = state.pose();
        Vec3 displacement = pose.position().subtract(item.position());
        if (!pose.position().equals(item.position())) {
            // May end the turns, if nothing ticks there. The item gets the rest of its state all the same.
            item.setPos(pose.position());
            item.recordMovement(MoverType.SELF, displacement);
        }
        if (pose.velocity().distanceToSqr(item.getDeltaMovement()) > SYNC_CHANGE_SQUARED) {
            item.needsSync = true;
        }
        item.setDeltaMovement(pose.velocity());

        item.verticalCollision = pose.onGround();
        item.verticalCollisionBelow = pose.onGround();
        item.minorHorizontalCollision = false;
        if (pose.onGround() && evidence != null) {
            ((SupportAccess) item).vanadium$standOn(evidence.support(), pose.blocked());
        } else {
            item.setOnGroundWithMovement(pose.onGround(), pose.blocked(), displacement);
        }
        item.fallDistance = pose.fallDistance();

        ((ItemMotionAccess) item).vanadium$setAge(state.timers().age());
        item.setPickUpDelay(state.timers().pickupDelay());
        known.installedTicks = state.ticks();
        known.noteGiven();

        // Of several landings since the last tick, only the last one counts.
        if (state.landings() != known.landings) {
            known.landings = state.landings();
            this.land(item, state.landedFrom());
        }
    }

    /** The end of {@code Entity.checkFallDamage}, which sculk sensors hear. */
    private void land(ItemEntity item, double fallDistance) {
        // Vanilla selects the landing effect with this offset, too.
        @SuppressWarnings("deprecation")
        BlockPos below = item.getOnPosLegacy();
        BlockState state = this.level.getBlockState(below);
        state.getBlock().fallOn(this.level, state, below, item, fallDistance);

        BlockState support = item.mainSupportingBlockPos.isPresent()
                ? this.level.getBlockState(item.mainSupportingBlockPos.get()) : state;
        this.level.gameEvent(GameEvent.HIT_GROUND, item.position(), GameEvent.Context.of(item, support));
    }

    /** The end of {@code ItemEntity.tick}. */
    private void mergeOrExpire(ItemEntity item, Vec3 from) {
        boolean changedBlock = Mth.floor(from.x) != Mth.floor(item.getX())
                || Mth.floor(from.y) != Mth.floor(item.getY()) || Mth.floor(from.z) != Mth.floor(item.getZ());
        if (item.tickCount % (changedBlock ? MOVING_MERGE_INTERVAL : MERGE_INTERVAL) == 0) {
            ((ItemMotionAccess) item).vanadium$mergeWithNeighbours();
        }
        if (!item.isRemoved() && item.getAge() >= DropTimers.LIFETIME) {
            item.discard();
        }
        this.merges.track(item);
    }

    /**
     * Vanilla goes on from where the live item is.
     *
     * @param settled for how many ticks it counts as suitable, below 0 to let it rest
     */
    private void end(AdoptedDrop known, int settled) {
        this.adopted.remove(known.item.getId());
        this.settling.put(known.item.getId(), settled);
        known.handle.retire();
        this.published.retire(known.turn);
        // An item at rest would meet the blocks again that were on its way before it had turns.
        ((EntityMovementsAccessor) known.item).vanadium$finalMovements().clear();
    }

    /**
     * Whether the level went on without this item, as it does where a chunk is loaded but ticks no entities. Its turns
     * may have gone on, which nobody should see. A server thread that is late misses nothing: the time stands still.
     */
    private boolean missedTicks(AdoptedDrop known) {
        return this.level.getGameTime() - known.lastTick > 1;
    }

    private boolean isGone(Entity entity) {
        return entity.isRemoved() || entity.level() != this.level;
    }
}
