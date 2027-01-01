package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.mixin.server.level.PassengerTickInvoker;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The boats of one level that have turns of their own ({@link OrdinaryBoats}), each with everybody in it. Where a boat
 * goes and where its riders sit is worked out on workers, whether or not the server thread gets anywhere. In each of
 * its ticks the vanilla boat is given the newest published pose, and the server thread does what needs the world:
 * effects of blocks, game events, pushes and getting on. Then each rider has its one vanilla tick, which ends in the
 * published seat.
 *
 * <p>What the world does to the vanilla boat goes the other way. A push is added to its turns, a teleport replaces its
 * pose, and the boxes of the entities around it are in its way. An entity that came into the way since holds up the
 * pose. Getting on or off ends the turns at once, because a life has one list of riders.
 *
 * <p>One per level, which closes it once the turns have ended. Server thread, except where it says otherwise.
 */
public final class VehicleTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** A boat gets its own turns in this tick of a suitable state: its riders' own turns have ended by then. */
    private static final int SETTLING_TICKS = 2;
    /** The same after a turn came to something that only vanilla can do, and would probably come to it again. */
    private static final int REST_TICKS = 100;

    /** How far a boat goes from where the server thread saw it, in blocks. It is moved after half of it. */
    private static final double RANGE = 4.0;

    /** Terrain so far around a boat is asked for before its first turn, in blocks. */
    private static final double PREPARED_DISTANCE = 2.0;

    /** Vanilla moves boats itself where there are more: each turn goes through all of them. Chosen, not measured. */
    private static final int MAX_OBSTACLES = 64;

    /** Vanilla's reach of a boat for those who get on and those it pushes, in blocks. */
    private static final double REACH = 0.2F;
    private static final double REACH_UP = -0.01F;

    /** Vanilla's distance covered per block, for steps. */
    private static final float STEP_SCALE = 0.6F;

    /** A boat without turns that may get some. */
    private static final class Waiting {
        /** For how many ticks it has been suitable; below 0 while it rests. */
        private int ticks;

        /** The last slot in which a turn has moved it, or the least value. */
        private long lastTurn = Long.MIN_VALUE;
    }

    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final TurnPool pool;
    private final VehicleSimulation simulation;
    private final PublishedVehicles published;

    /** By entity id, as the next. */
    private final Int2ObjectOpenHashMap<AdoptedBoat> adopted = new Int2ObjectOpenHashMap<>();
    private final Int2ObjectOpenHashMap<Waiting> waiting = new Int2ObjectOpenHashMap<>();

    private long installed;
    private long corrected;
    private long seated;
    private boolean warnedOfFullPool;
    private boolean closed;

    /** Before the level ticks, once the data packs are loaded. */
    public VehicleTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.level = level;
        this.columns = columns;
        this.pool = server.turns();
        this.simulation = new VehicleSimulation(server.publications(), this.pool.workerCount(), server.clock(),
                server::requireRunning, columns::view, BoatBlocks.ofRegisteredBlocks());
        this.published = new PublishedVehicles(server.publications(), server.hostPublisher(), columns.dimension());
    }

    /**
     * In place of {@code ServerLevel.tickNonPassenger} for an entity, before its {@code commonTick}. Returns whether
     * the tick is done, also for the riders; if not, vanilla has to do all of it.
     */
    public boolean tick(Entity entity) {
        AbstractBoat boat = OrdinaryBoats.ofPortedType(entity);
        if (boat == null || this.closed) {
            return false;
        }

        this.published.retryRetirements();
        AdoptedBoat known = this.adopted.get(boat.getId());
        if (known == null) {
            known = this.adoptIfSettled(boat);
            if (known == null) {
                return false;
            }
            this.follow(known);
            return true;
        }
        if (this.missedTicks(known)) {
            this.end(known);
            return false;
        }

        boolean keeps = this.keeps(known);
        VehicleTree tree = known.tree();
        boolean hasMoved = tree != null && tree.lastTurn() > known.installedTurn && !known.wasMoved();
        // A boat that was moved in this slot already doesn't get vanilla's tick on top.
        if (keeps || hasMoved) {
            this.follow(known);
        }
        if (!keeps) {
            this.end(known);
        }
        return keeps || hasMoved;
    }

    /**
     * Ends the turns of a boat, or those of the boat that the entity rides, when the level no longer ticks it. The
     * vanilla entities stay as they are, so this may be called from the level's entity callbacks. Does nothing for
     * others.
     */
    public void remove(Entity entity) {
        if (entity.getVehicle() instanceof AbstractBoat boat) {
            this.ridersChange(boat);
        }
        if (entity instanceof AbstractBoat boat) {
            this.ridersChange(boat);
            this.waiting.remove(boat.getId());
        }
    }

    /**
     * Before somebody gets on or off a boat, or the boat itself gets on something. It and its riders stay where the
     * server thread has them, and vanilla goes on from there.
     */
    public void ridersChange(AbstractBoat boat) {
        if (this.closed) {
            // The last pose can take a boat out of ticking range. Closing settles every boat by itself.
            return;
        }
        AdoptedBoat known = this.adopted.get(boat.getId());
        if (known != null && known.boat == boat) {
            this.end(known);
        }
    }

    /**
     * Ends all turns and gives the vanilla boats and their riders the poses that were published last, for the save.
     * Those that somebody else has moved since their last tick keep what they have. After the pool has closed, or while
     * it runs if the level goes alone. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        for (AdoptedBoat known : List.copyOf(this.adopted.values())) {
            // What is published goes with the server, whose publisher may be of no use any more.
            known.handle.retire();
            this.giveLastPose(known);
            this.forget(known);
        }
        this.waiting.clear();
    }

    public VehicleProgress progress() {
        return new VehicleProgress(this.installed, this.corrected, this.seated);
    }

    /** For tests: what the turns of a boat look like, or null if vanilla ticks it. */
    @Nullable AdoptedBoat adopted(Entity entity) {
        return this.adopted.get(entity.getId());
    }

    /** For tests, from any thread: every turn of this level that begins from now on passes this gate. */
    public void setGate(VehicleGate gate) {
        this.simulation.setGate(gate);
    }

    /** Gives a boat its own turns after enough ticks in a suitable state, or returns null. */
    private @Nullable AdoptedBoat adoptIfSettled(AbstractBoat boat) {
        Waiting waiting = this.waiting.get(boat.getId());
        if (waiting != null && waiting.ticks < 0) {
            waiting.ticks++;
            return null;
        }
        List<Rider> riders = OrdinaryBoats.isSuitable(this.level.getWorldBorder(), boat)
                ? OrdinaryBoats.ridersOf(boat) : null;
        if (riders == null) {
            this.waiting.remove(boat.getId());
            return null;
        }

        if (waiting == null) {
            waiting = new Waiting();
            this.waiting.put(boat.getId(), waiting);
        }
        waiting.ticks++;
        if (waiting.ticks < SETTLING_TICKS) {
            this.columns.prepare(boat.getBoundingBox().inflate(PREPARED_DISTANCE));
            return null;
        }

        List<AABB> obstacles = this.obstaclesIn(boat, regionAround(boat));
        if (obstacles.size() > MAX_OBSTACLES) {
            // Looking again in every tick would cost more than vanilla's own search does.
            waiting.ticks = -REST_TICKS;
            return null;
        }
        return this.adopt(boat, riders, obstacles, waiting.lastTurn);
    }

    /** @param earlierTurn the last slot in which an earlier life of the boat has moved it */
    private @Nullable AdoptedBoat adopt(AbstractBoat boat, List<Rider> riders, List<AABB> obstacles,
                                        long earlierTurn) {
        // The slot that is due is the first one's: vanilla doesn't tick the boat in this tick any more.
        long lastTurn = Math.max(this.simulation.clock().slot() - 1, earlierTurn);
        VehicleTree tree = VehicleTree.adopted(OrdinaryBoats.traitsOf(boat), riders, OrdinaryBoats.poseOf(boat),
                lastTurn);
        VehicleInput input = new VehicleInput(Vec3.ZERO, regionAround(boat), obstacles);
        EntityMotion motion = EntityMotion.of(boat);
        VehicleTurn turn = this.published.create(this.simulation, boat.getUUID(), tree, input, motion, boat.getId());
        if (turn == null) {
            return null;
        }

        int home = (HashCommon.mix(boat.getId()) >>> 1) % this.pool.workerCount();
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            this.published.retire(turn);
            motion.end();
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("There are too many boats for Vanadium to simulate: Minecraft ticks the others itself");
            }
            return null;
        }

        this.waiting.remove(boat.getId());
        AdoptedBoat known = new AdoptedBoat(boat, turn, handle, input, lastTurn);
        this.adopted.put(boat.getId(), known);
        ((BoatAccess) boat).vanadium$setTurns(this);
        handle.signal();
        return known;
    }

    /** Tells the turns what is new. False if the boat has to go back to vanilla. */
    private boolean keeps(AdoptedBoat known) {
        AbstractBoat boat = known.boat;
        VehicleTree tree = known.tree();
        if (tree == null || tree.handedBack() || !OrdinaryBoats.isSuitable(this.level.getWorldBorder(), boat)
                || !tree.riders().equals(OrdinaryBoats.ridersOf(boat))) {
            return false;
        }

        known.collectPushes();
        AABB region = known.input.region();
        Vec3 center = region.getCenter();
        Vec3 middle = boat.getBoundingBox().getCenter();
        if (Math.abs(middle.x - center.x) > RANGE / 2.0 || Math.abs(middle.y - center.y) > RANGE / 2.0
                || Math.abs(middle.z - center.z) > RANGE / 2.0) {
            region = regionAround(boat);
        }
        known.obstacles = this.obstaclesIn(boat, region);
        if (known.obstacles.size() > MAX_OBSTACLES) {
            return false;
        }

        VehicleInput input = new VehicleInput(known.impulse, region, known.obstacles);
        if (!input.equals(known.input) && this.published.tell(known.turn, input)) {
            known.input = input;
        }
        return true;
    }

    private static AABB regionAround(AbstractBoat boat) {
        return boat.getBoundingBox().inflate(RANGE);
    }

    /** The boxes of everything there that stops the boat: {@code EntityGetter.getEntityCollisions}. */
    private List<AABB> obstaclesIn(AbstractBoat boat, AABB region) {
        List<AABB> boxes = new ArrayList<>();
        // Without spectators.
        for (Entity entity : this.level.getEntities(boat, region)) {
            if (boat.canCollideWith(entity)) {
                boxes.add(entity.getBoundingBox());
            }
        }
        return List.copyOf(boxes);
    }

    /** A tick of the vanilla boat, whose motion is already published, and of its riders. */
    private void follow(AdoptedBoat known) {
        AbstractBoat boat = known.boat;
        known.lastTick = this.level.getGameTime();
        Vec3 from = boat.position();
        boat.commonTick();
        if (boat.getHurtTime() > 0) {
            boat.setHurtTime(boat.getHurtTime() - 1);
        }
        if (boat.getDamage() > 0.0F) {
            boat.setDamage(boat.getDamage() - 1.0F);
        }

        // The current that it finds is in the turns already.
        Vec3 velocity = boat.getDeltaMovement();
        boat.baseTick();
        if (this.isGone(boat)) {
            return;
        }
        boat.setDeltaMovement(velocity);

        VehicleTree tree = this.install(known);
        Vec3 to = boat.position();
        // Vanilla does this twice for boats.
        boat.applyEffectsFromBlocks(from, to);
        if (!this.isGone(boat)) {
            boat.applyEffectsFromBlocks(from, to);
        }
        if (!this.isGone(boat)) {
            this.meetNeighbours(boat);
        }
        this.tickRiders(boat, tree);
    }

    /** Gives the vanilla boat the published pose. Null if vanilla has to find the riders' seats. */
    private @Nullable VehicleTree install(AdoptedBoat known) {
        AbstractBoat boat = known.boat;
        if (known.wasMoved() && !this.acceptMove(known)) {
            return null;
        }
        VehicleTree tree = known.tree();
        if (tree == null) {
            return null;
        }

        Vec3 position = tree.pose().position();
        AABB target = ((BoatAccess) boat).vanadium$boxAt(position);
        if (Obstacles.isEntered(boat.getBoundingBox(), target, known.obstacles)) {
            // Somebody has come there since the turn looked. The next one begins from here and is stopped.
            this.corrected++;
            this.acceptMove(known);
            return null;
        }

        Vec3 displacement = position.subtract(boat.position());
        if (tree.lastTurn() > known.installedTurn) {
            this.installed++;
        }
        give(known, tree);

        boat.moveDist += (float) displacement.horizontalDistance() * STEP_SCALE;
        boat.flyDist += (float) displacement.length() * STEP_SCALE;
        if (boat.moveDist > known.nextStep) {
            this.step(known);
        }
        return tree;
    }

    /** Lets the turns go on from where the vanilla boat is. False if that has to wait for the next tick. */
    private boolean acceptMove(AdoptedBoat known) {
        // The velocity has all pushes in it, so the turns have to know of them all.
        if (!known.input.impulse().equals(known.impulse)
                || !this.published.move(known.turn, OrdinaryBoats.poseOf(known.boat), known.impulse)) {
            return false;
        }
        known.noteGiven();
        return true;
    }

    private static void give(AdoptedBoat known, VehicleTree tree) {
        AbstractBoat boat = known.boat;
        BoatPose pose = tree.pose();
        Vec3 displacement = pose.position().subtract(boat.position());
        boat.setPos(pose.position());
        // With the pushes that no turn has used yet.
        boat.setDeltaMovement(pose.velocity().add(known.impulse.subtract(tree.impulse())));
        boat.verticalCollision = pose.onGround();
        boat.verticalCollisionBelow = pose.onGround();
        boat.setOnGroundWithMovement(pose.onGround(), pose.blocked(), displacement);
        boat.fallDistance = pose.fallDistance();
        ((BoatAccess) boat).vanadium$setCarried(pose.status(), pose.lastVerticalSpeed());
        known.installedTurn = tree.lastTurn();
        known.noteGiven();
    }

    /** Boats are heard by sculk sensors only. */
    private void step(AdoptedBoat known) {
        AbstractBoat boat = known.boat;
        BlockState state = this.level.getBlockState(boat.getOnPos());
        if (state.isAir()) {
            return;
        }
        if (boat.onGround()) {
            known.nextStep = (int) boat.moveDist + 1;
            this.level.gameEvent(GameEvent.STEP, boat.position(), GameEvent.Context.of(boat, state));
        } else if (boat.isInWater()) {
            known.nextStep = (int) boat.moveDist + 1;
            boat.gameEvent(GameEvent.SWIM);
        }
    }

    /** The end of {@code AbstractBoat.tick}: who gets on, and who is pushed. */
    private void meetNeighbours(AbstractBoat boat) {
        int maxRiders = ((BoatAccess) boat).vanadium$maxRiders();
        for (Entity entity : this.level.getEntities(boat, boat.getBoundingBox().inflate(REACH, REACH_UP, REACH),
                EntitySelector.pushableBy(boat))) {
            if (boat.getPassengers().size() < maxRiders && !entity.isPassenger() && boat.hasEnoughSpaceFor(entity)
                    && entity instanceof LivingEntity && !entity.is(EntityTypeTags.CANNOT_BE_PUSHED_ONTO_BOATS)) {
                entity.startRiding(boat);
            } else {
                boat.push(entity);
            }
        }
    }

    /**
     * The one tick that each rider has, as vanilla gives it.
     *
     * @param tree whose seats they get, or null if vanilla finds them
     */
    private void tickRiders(AbstractBoat boat, @Nullable VehicleTree tree) {
        SeatedRiders seats = tree == null ? null : new SeatedRiders(tree);
        BoatAccess access = (BoatAccess) boat;
        access.vanadium$setSeated(seats);
        try {
            for (Entity rider : boat.getPassengers()) {
                ((PassengerTickInvoker) this.level).vanadium$tickPassenger(boat, rider);
            }
        } finally {
            access.vanadium$setSeated(null);
        }
        if (seats != null) {
            this.seated += seats.placed();
        }
    }

    /** Vanilla goes on from where the live boat is, and all viewers hear of that place first. */
    private void end(AdoptedBoat known) {
        if (this.adopted.get(known.boat.getId()) != known) {
            // Somebody got on or off during the boat's tick.
            return;
        }

        VehicleTree tree = known.tree();
        Waiting waiting = new Waiting();
        waiting.lastTurn = known.installedTurn;
        if (tree != null && tree.handedBack() || known.obstacles.size() > MAX_OBSTACLES) {
            waiting.ticks = -REST_TICKS;
        }
        this.waiting.put(known.boat.getId(), waiting);

        known.handle.retire();
        this.published.retire(known.turn);
        this.forget(known);
    }

    private void forget(AdoptedBoat known) {
        this.adopted.remove(known.boat.getId());
        ((BoatAccess) known.boat).vanadium$setTurns(null);
        EntityMotion.of(known.boat).end();
    }

    private void giveLastPose(AdoptedBoat known) {
        AbstractBoat boat = known.boat;
        VehicleTree tree = known.tree();
        if (tree == null || this.isGone(boat) || boat.isPassenger() || known.wasMoved() || this.missedTicks(known)) {
            return;
        }

        known.collectPushes();
        give(known, tree);
        BoatAccess access = (BoatAccess) boat;
        access.vanadium$setSeated(new SeatedRiders(tree));
        try {
            boat.getPassengers().forEach(boat::positionRider);
        } finally {
            access.vanadium$setSeated(null);
        }
    }

    /**
     * Whether the level went on without this boat, as it does where a chunk is loaded but ticks no entities. Its turns
     * may have gone on, which nobody should see. A server thread that is late misses nothing: the time stands still.
     */
    private boolean missedTicks(AdoptedBoat known) {
        return this.level.getGameTime() - known.lastTick > 1;
    }

    private boolean isGone(Entity entity) {
        return entity.isRemoved() || entity.level() != this.level;
    }
}
