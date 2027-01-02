package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.drop.DropBlocks;
import com.synsenetwork.vanadium.drop.DropEvidence;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.LivePoses;
import com.synsenetwork.vanadium.drop.OrdinaryDrops;
import com.synsenetwork.vanadium.drop.SolidEntities;
import com.synsenetwork.vanadium.mixin.world.entity.EntityMovementsAccessor;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The experience orbs of one level that have turns of their own: those that fall, bounce, lie or fly to a player where
 * it is dry. Their motion, their age and whom they follow are worked out on workers, whether or not the server thread
 * gets anywhere. In each of its ticks the vanilla orb is given the newest published state, and the server thread does
 * what needs the world: effects of blocks, game events, merges, and the removal of an orb whose time is over.
 *
 * <p>The vanilla orb stays the truth. Players take from it, and others merge with it, as if there were no turns, and
 * the save has it as it is. Its value and its count are never published, so no turn can bring back what was taken. If
 * anything else moves or pushes the orb or sets its age, its turns end with what they haven't given it yet, and vanilla
 * ticks it in the same tick. It gets others soon after.
 *
 * <p>One per level, which closes it. Server thread, except where it says otherwise.
 */
public final class OrbTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** An orb gets its own turns in this tick of a suitable state. Its terrain is copied before. */
    private static final int SETTLING_TICKS = 2;
    /** The same after a turn came to something that only vanilla can do, and would probably come to it again. */
    private static final int REST_TICKS = 100;

    /** Terrain so far around an orb is asked for before its first turn, in blocks. */
    private static final double PREPARED_DISTANCE = 2.0;

    /** An orb looks for others to merge with in the first of so many ticks. */
    private static final int MERGE_INTERVAL = 20;

    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final TurnPool pool;
    private final OrbSimulation simulation;
    private final PublishedOrbs published;
    private final SolidEntities solids;
    private final LivePoses poses;

    /** By entity id. */
    private final Int2ObjectOpenHashMap<AdoptedOrb> adopted = new Int2ObjectOpenHashMap<>();

    /** By entity id, for how many ticks an orb has been suitable; below 0 while it rests. */
    private final Int2IntOpenHashMap settling = new Int2IntOpenHashMap();

    private long adoptions;
    private long installed;
    private long proven;
    private long disturbed;
    private boolean warnedOfFullPool;
    private boolean closed;

    /** Before the level ticks, once the data packs are loaded. */
    public OrbTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.level = level;
        this.columns = columns;
        this.pool = server.turns();
        this.simulation = new OrbSimulation(server.publications(), this.pool.workerCount(), server.clock(),
                server::requireRunning, columns::view, DropBlocks.ofRegisteredBlocks());
        this.published = new PublishedOrbs(server.publications(), server.hostPublisher(), columns.dimension());
        this.solids = new SolidEntities(level);
        this.poses = new LivePoses(level, columns, server.publications());
    }

    /**
     * Shows the turns where the players are. Once per tick of the level, before its entities tick, and also while the
     * game is frozen: players move then, too.
     */
    public void pump() {
        if (this.closed) {
            return;
        }
        this.solids.clear();
        this.published.retryRetirements();
        if (!this.adopted.isEmpty()) {
            this.showPlayers();
        }
    }

    private void showPlayers() {
        List<OrbTarget> targets = new ArrayList<>();
        for (ServerPlayer player : this.level.players()) {
            if (!player.isSpectator()) {
                Vec3 position = player.position();
                targets.add(new OrbTarget(player.getUUID(), position,
                        position.add(0.0, player.getEyeHeight() / 2.0, 0.0), !player.isDeadOrDying()));
            }
        }
        this.simulation.setTargets(new OrbTargets(targets));
    }

    /**
     * In place of {@code ServerLevel.tickNonPassenger} for an entity, before its {@code commonTick}. Returns whether
     * the tick is done; if not, vanilla has to do all of it.
     */
    public boolean tick(Entity entity) {
        // By exact class: a mod's orb may do more.
        if (this.closed || entity.getClass() != ExperienceOrb.class) {
            return false;
        }

        ExperienceOrb orb = (ExperienceOrb) entity;
        AdoptedOrb known = this.adopted.get(orb.getId());
        if (known == null) {
            return this.adoptIfSettled(orb);
        }

        OrbState state = known.state();
        if (known.wasChanged()) {
            this.disturbed++;
            this.end(known, 0);
            return false;
        }
        if (state == null || this.missedTicks(known) || !this.isSuitable(orb) || !this.keepsRange(known)) {
            this.end(known, 0);
            return false;
        }
        if (state.handedBack() && known.has(state)) {
            this.end(known, -REST_TICKS);
            return false;
        }

        this.follow(known, state);
        // An orb that was given something in this tick doesn't get vanilla's on top. That one begins with the next.
        if (state.handedBack() && this.adopted.get(orb.getId()) == known) {
            this.end(known, -REST_TICKS);
        }
        return true;
    }

    /**
     * Ends the turns of an entity that the level no longer ticks: it is unloaded, removed, taken along by another or
     * out of entity-ticking range. The vanilla orb stays as it is, so this may be called from the level's entity
     * callbacks. Does nothing for others.
     */
    public void remove(Entity entity) {
        if (this.closed || !(entity instanceof ExperienceOrb)) {
            return;
        }
        AdoptedOrb known = this.adopted.get(entity.getId());
        if (known != null && known.orb == entity) {
            this.end(known, 0);
        }
        this.settling.remove(entity.getId());
    }

    /**
     * After the server has reloaded its tags. What the turns have worked out with the old ones reaches no live orb: all
     * of them end, also one under way, and vanilla goes on from the live orbs until they get others.
     */
    public void reloadMaterials() {
        if (this.closed) {
            return;
        }

        // First, so that no orb gets turns with the old ones.
        this.simulation.setBlocks(DropBlocks.ofRegisteredBlocks());
        for (AdoptedOrb known : List.copyOf(this.adopted.values())) {
            this.end(known, 0);
        }
        // What orbs rest from may be gone with the old tags.
        this.settling.clear();
    }

    /**
     * Before the level is saved for the last time. The vanilla orbs have all their state as of their last tick, so what
     * the turns have worked out since is dropped. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        // What is published goes with the server, whose publisher may be of no use any more.
        for (AdoptedOrb known : this.adopted.values()) {
            known.handle.retire();
        }
        this.adopted.clear();
        this.settling.clear();
        this.solids.clear();
        this.simulation.setTargets(OrbTargets.NONE);
    }

    public OrbProgress progress() {
        return new OrbProgress(this.adoptions, this.installed, this.proven, this.disturbed);
    }

    /** For tests: what the turns of an orb look like, or null if vanilla ticks it. */
    @Nullable AdoptedOrb adopted(Entity entity) {
        return this.adopted.get(entity.getId());
    }

    /** For tests, from any thread: every turn of this level that begins from now on passes this gate. */
    public void setGate(OrbGate gate) {
        this.simulation.setGate(gate);
    }

    /** Whether the orb is in a state that its turns know. The blocks around it are the turns' matter. */
    private boolean isSuitable(ExperienceOrb orb) {
        return ((OrbAccess) orb).vanadium$age() < OrbState.LIFETIME
                && OrdinaryDrops.movesFreely(this.level.getWorldBorder(), orb);
    }

    /** Gives an orb its own turns after enough ticks in a suitable state. Returns whether its tick is done. */
    private boolean adoptIfSettled(ExperienceOrb orb) {
        int settled = this.settling.get(orb.getId()) + 1;
        if (settled <= 0) {
            this.settling.put(orb.getId(), settled);
            return false;
        }
        if (!this.isSuitable(orb)) {
            this.settling.remove(orb.getId());
            return false;
        }
        if (settled < SETTLING_TICKS) {
            this.settling.put(orb.getId(), settled);
            this.columns.prepare(orb.getBoundingBox().inflate(PREPARED_DISTANCE));
            return false;
        }
        if (this.solids.areIn(DropRange.around(orb.getBoundingBox()).region(), orb)) {
            return false;
        }

        // The last one of vanilla's. The turns go on from what it leaves behind, in the slot after this one.
        orb.commonTick();
        orb.tick();
        if (!this.isGone(orb) && this.isSuitable(orb)) {
            this.adopt(orb);
        }
        return true;
    }

    private void adopt(ExperienceOrb orb) {
        if (this.adopted.isEmpty()) {
            // Nobody has shown them since the last orb went.
            this.showPlayers();
        }
        Player followed = ((OrbAccess) orb).vanadium$followedPlayer();
        OrbState state = OrbState.adopted(OrdinaryDrops.sizeOf(orb), OrdinaryDrops.poseOf(orb),
                ((OrbAccess) orb).vanadium$age(), followed == null ? null : followed.getUUID(),
                this.simulation.clock().slot());
        OrbTurn turn = this.published.create(this.simulation, orb.getUUID(), state,
                DropRange.around(orb.getBoundingBox()));
        if (turn == null) {
            return;
        }

        int home = (HashCommon.mix(orb.getId()) >>> 1) % this.pool.workerCount();
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            this.published.retire(turn);
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("There are too many experience orbs for Vanadium to simulate: "
                        + "Minecraft ticks the others itself");
            }
            return;
        }

        this.settling.remove(orb.getId());
        this.adopted.put(orb.getId(), new AdoptedOrb(orb, turn, handle, this.level.getGameTime()));
        this.adoptions++;
        handle.signal();
    }

    /** Lets the orb go further if it has come far. False if something solid is too near for its turns. */
    private boolean keepsRange(AdoptedOrb known) {
        DropRange range = known.turn.range().movedWith(known.orb.getBoundingBox());
        if (this.solids.areIn(range.region(), known.orb)) {
            return false;
        }
        if (range != known.turn.range()) {
            known.turn.setRange(range);
        }
        return true;
    }

    /** A tick of the vanilla orb, whose motion and age are already published. */
    private void follow(AdoptedOrb known, OrbState state) {
        ExperienceOrb orb = known.orb;
        known.lastTick = this.level.getGameTime();
        Vec3 from = orb.position();
        orb.commonTick();

        // Where a turn isn't done the orb stays as it was given last, which the evidence is about, too.
        DropEvidence evidence = this.poses.ifCurrent(state.evidence());
        if (!known.has(state)) {
            this.installed++;
            this.install(known, state, evidence);
        }
        if (this.isGone(orb)) {
            return;
        }

        if (this.poses.tickBase(orb, evidence)) {
            this.proven++;
        }
        if (this.isGone(orb)) {
            return;
        }

        this.poses.applyBlocks(orb, from, evidence);
        if (!this.isGone(orb)) {
            mergeOrExpire(orb);
        }
    }

    /** Gives the vanilla orb the published state, and the world what comes of it. */
    private void install(AdoptedOrb known, OrbState state, @Nullable DropEvidence evidence) {
        ExperienceOrb orb = known.orb;
        this.poses.install(orb, state.pose(), evidence);
        ((OrbAccess) orb).vanadium$setAge(state.age());
        this.keepFollowing(orb, state.followed());
        known.noteGiven();

        // Of several landings since the last tick, only the last one counts.
        if (state.landings() != known.landings) {
            known.landings = state.landings();
            this.poses.land(orb, state.landedFrom());
        }
    }

    /** So that vanilla goes on with the same player if it gets the orb back. */
    private void keepFollowing(ExperienceOrb orb, @Nullable UUID target) {
        Player followed = ((OrbAccess) orb).vanadium$followedPlayer();
        // A player who respawns is another one with the same UUID.
        boolean isSame = followed == null ? target == null
                : !followed.isRemoved() && followed.getUUID().equals(target);
        if (!isSame) {
            ((OrbAccess) orb).vanadium$follow(target == null ? null : this.level.getPlayerByUUID(target));
        }
    }

    /** What vanilla does in the orb's tick beside moving it. A younger orb that merges makes this one younger. */
    private static void mergeOrExpire(ExperienceOrb orb) {
        if (orb.tickCount % MERGE_INTERVAL == 1) {
            ((OrbAccess) orb).vanadium$scanForMerges();
        }
        if (!orb.isRemoved() && ((OrbAccess) orb).vanadium$age() >= OrbState.LIFETIME) {
            orb.discard();
        }
    }

    /**
     * Vanilla goes on from where the live orb is.
     *
     * @param settled for how many ticks it counts as suitable, below 0 to let it rest
     */
    private void end(AdoptedOrb known, int settled) {
        this.adopted.remove(known.orb.getId());
        this.settling.put(known.orb.getId(), settled);
        known.handle.retire();
        this.published.retire(known.turn);
        // An orb at rest would meet the blocks again that were on its way before it had turns.
        ((EntityMovementsAccessor) known.orb).vanadium$finalMovements().clear();
    }

    /**
     * Whether the level went on without this orb, as it does where a chunk is loaded but ticks no entities. Its turns
     * may have gone on, which nobody should see. A server thread that is late misses nothing: the time stands still.
     */
    private boolean missedTicks(AdoptedOrb known) {
        return this.level.getGameTime() - known.lastTick > 1;
    }

    private boolean isGone(Entity entity) {
        return entity.isRemoved() || entity.level() != this.level;
    }
}
