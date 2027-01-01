package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.vehicle.VehicleGate;
import com.synsenetwork.vanadium.vehicle.VehicleProgress;
import com.synsenetwork.vanadium.vehicle.VehicleTrace;
import com.synsenetwork.vanadium.vehicle.VehicleTurns;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two boats with a cow and a pig each in a pool. While a worker is held with one boat's turn, the other boat moves and
 * everybody has one tick per tick. Riders get off, a boat is removed and a chunk unloads under a held turn, and
 * afterwards every entity is there once.
 */
final class VehicleChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from the players and from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-30, 60);

    /** The pool's walls, in the chunk on both axes. */
    private static final int FIRST_WALL = 1;
    private static final int LAST_WALL = 14;
    private static final int WALL_HEIGHT = 3;

    /** In the chunk, and above the ground. */
    private static final Vec3 BOAT = new Vec3(4.5, 0.5, 7.5);
    private static final Vec3 NEIGHBOUR = new Vec3(8.5, 0.5, 7.5);

    private static final Vec3 PUSH = new Vec3(0.15, 0.0, 0.0);
    /** Less than the push makes of it, in blocks. */
    private static final double PUSHED_DISTANCE = 0.5;

    /** How far the first of two animals sits in front of the boat's middle, and the second behind, in blocks. */
    private static final double SEAT_DISTANCE = 0.4;
    private static final double TOLERANCE = 1.0E-5;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_vehicle_checks", "release");

    /** A boat with its riders. The entities are other ones after the chunk has loaded again. */
    private record Crew(Boat boat, Entity cow, Entity pig) {
    }

    private final ServerLevel level;
    private final VehicleTurns turns;
    private final VehicleTrace trace;

    /** From the step that adds them on. */
    private @Nullable Crew crew;
    private @Nullable Crew neighbour;

    /** When the turn was held. */
    private Vec3 heldAt = Vec3.ZERO;
    private Vec3 neighbourAt = Vec3.ZERO;
    private int[] tickCounts = new int[0];
    private VehicleProgress before = new VehicleProgress(0, 0, 0);

    VehicleChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.turns = Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level")
                .vehicles();
        this.trace = new VehicleTrace(this.turns);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.trace.release());
    }

    /** Needs no client. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("vehicles: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("vehicles: the chunk ticks entities", LIMIT, this::isTicking);
        checks.then("vehicles: build a pool and add two boats with a cow and a pig each", () -> {
            this.build();
            this.crew = this.addCrew(BOAT);
            this.neighbour = this.addCrew(NEIGHBOUR);
        });
        checks.await("vehicles: both have turns with both riders", LIMIT,
                () -> this.hasTurns(this.crew()) && this.hasTurns(this.neighbour()));

        this.scheduleIndependence(checks);
        this.scheduleDismount(checks);
        this.scheduleRemoval(checks);
        this.scheduleUnload(checks);

        checks.then("vehicles: remove everything and let the chunk go", () -> {
            this.turns.setGate(VehicleGate.OPEN);
            this.level.getEntities((Entity) null, this.pool()).forEach(Entity::discard);
            this.fill(FIRST_WALL, LAST_WALL, WALL_HEIGHT, Blocks.AIR.defaultBlockState());
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /** The boat stays held for {@link #scheduleDismount}. */
    private void scheduleIndependence(TickedChecks checks) {
        this.holdTurn(checks, "held boat");
        checks.await("held boat: it is where everybody sees it", LIMIT,
                () -> this.crew().boat.position().equals(this.trace.position(this.crew().boat)));
        checks.then("held boat: push both", () -> {
            this.heldAt = this.crew().boat.position();
            this.neighbourAt = this.neighbour().boat.position();
            this.tickCounts = this.tickCounts();
            this.before = this.turns.progress();
            this.crew().boat.push(PUSH);
            this.neighbour().boat.push(PUSH);
        });
        checks.await("held boat: the other one moves", LIMIT, () -> {
            check(this.crew().boat.position().equals(this.heldAt), "the held boat moved");
            return this.neighbour().boat.getX() > this.neighbourAt.x + PUSHED_DISTANCE;
        });
        checks.then("held boat: every rider has a seat and had as many ticks as its boat", () -> {
            this.checkSeats(this.crew());
            this.checkSeats(this.neighbour());
            int[] now = this.tickCounts();
            for (int i = 0; i < now.length; i++) {
                int ticks = now[i] - this.tickCounts[i];
                check(ticks > 0 && ticks == now[0] - this.tickCounts[0],
                        "entity " + i + " had " + ticks + " ticks and the first boat " + (now[0] - this.tickCounts[0]));
            }

            VehicleProgress progress = this.turns.progress();
            check(progress.installed() > this.before.installed(), "no pose came from a turn");
            check(progress.seated() > this.before.seated(), "no seat came from a turn");
        });
    }

    private void scheduleDismount(TickedChecks checks) {
        checks.then("dismount: the pig gets off and is removed while the turn with it is held", () -> {
            Entity pig = this.crew().pig;
            pig.stopRiding();
            check(this.trace.position(this.crew().boat) == null, "the boat kept its turns without the pig");
            pig.discard();
            this.trace.release();
        });
        checks.await("dismount: the boat has turns with the cow alone", LIMIT,
                () -> this.trace.riders(this.crew().boat).equals(List.of(this.crew().cow.getUUID())));
        checks.then("dismount: nobody came back", () -> {
            check(this.crew().boat.getPassengers().equals(List.of(this.crew().cow)), "the boat has other riders");
            check(this.level.getEntity(this.crew().pig.getUUID()) == null, "the pig is there again");
            this.checkCounts(2, 2, 1);
        });
    }

    private void scheduleRemoval(TickedChecks checks) {
        checks.then("removal: hold the other boat's turn", () -> this.trace.hold(this.neighbour().boat));
        checks.await("removal: it is held", LIMIT, () -> this.trace.heldWorker() != null);
        checks.then("removal: remove the boat and release the turn", () -> {
            this.neighbour().boat.discard();
            check(!this.neighbour().cow.isPassenger() && !this.neighbour().pig.isPassenger(),
                    "riders of a boat that is gone");
            this.trace.release();
        });
        checks.await("removal: the worker is done with it", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.then("removal: its riders are there once, and the boat isn't", () -> {
            check(this.trace.position(this.neighbour().boat) == null, "a removed boat has turns");
            this.checkCounts(1, 2, 1);
            this.neighbour().cow.discard();
            this.neighbour().pig.discard();
        });
    }

    /** The old turn ends after the boat's chunk has gone, and before the boat comes back with the same UUID. */
    private void scheduleUnload(TickedChecks checks) {
        this.holdTurn(checks, "unload");
        checks.then("unload: let the chunk go", () -> this.level.getChunkSource().updateChunkForced(CHUNK, false));
        checks.await("unload: the boat is gone", LIMIT, () -> this.crew().boat.isRemoved()
                && this.level.getEntity(this.crew().boat.getUUID()) == null);
        checks.then("unload: release the turn and load the chunk again", () -> {
            check(this.trace.position(this.crew().boat) == null, "a boat that isn't loaded has turns");
            this.trace.release();
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
        });
        checks.await("unload: the boat is there again and has turns", LIMIT, () -> {
            Entity boat = this.level.getEntity(this.crew().boat.getUUID());
            UUID cow = this.crew().cow.getUUID();
            return this.isTicking() && boat != null && this.trace.riders(boat).equals(List.of(cow));
        });
        checks.then("unload: everybody is there once", () -> {
            this.checkCounts(1, 1, 0);
            Entity boat = Objects.requireNonNull(this.level.getEntity(this.crew().boat.getUUID()));
            check(boat != this.crew().boat, "the chunk never unloaded");
            check(boat.position().distanceTo(this.crew().boat.position()) < 1.0, "the boat came back elsewhere");
        });
    }

    /** Afterwards a worker is held with a turn of the first boat. */
    private void holdTurn(TickedChecks checks, String part) {
        checks.then(part + ": hold its turn", () -> this.trace.hold(this.crew().boat));
        checks.await(part + ": a worker is held", LIMIT, () -> this.trace.heldWorker() != null);
        checks.then(part + ": it is one of Vanadium's", () ->
                check(this.isHeldWorkerBusy(), "the pose isn't worked out in a turn"));
    }

    /** Whether the worker that was held still runs a turn of a boat. */
    private boolean isHeldWorkerBusy() {
        Thread worker = this.trace.heldWorker();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        return vanadium.turns().runningTurns().stream()
                .anyMatch(turn -> turn.thread() == worker && turn.handle().turn().toString().startsWith("boat "));
    }

    /** Of the boats and then their riders. */
    private int[] tickCounts() {
        Crew crew = this.crew();
        Crew neighbour = this.neighbour();
        return List.of(crew.boat, neighbour.boat, crew.cow, crew.pig, neighbour.cow, neighbour.pig).stream()
                .mapToInt(entity -> entity.tickCount).toArray();
    }

    private void checkSeats(Crew crew) {
        check(crew.boat.getPassengers().equals(List.of(crew.cow, crew.pig)), "the riders have changed their order");
        // The boats head for z +, and none has turned.
        check(Math.abs(crew.cow.getZ() - crew.boat.getZ() - SEAT_DISTANCE) < TOLERANCE
                && Math.abs(crew.pig.getZ() - crew.boat.getZ() + SEAT_DISTANCE) < TOLERANCE
                && Math.abs(crew.cow.getX() - crew.boat.getX()) < TOLERANCE
                && Math.abs(crew.pig.getX() - crew.boat.getX()) < TOLERANCE,
                () -> "the riders of the boat at " + crew.boat.position() + " are at " + crew.cow.position() + " and "
                        + crew.pig.position());
    }

    private void checkCounts(int boats, int cows, int pigs) {
        this.checkCount(EntityTypes.OAK_BOAT, boats);
        this.checkCount(EntityTypes.COW, cows);
        this.checkCount(EntityTypes.PIG, pigs);
    }

    private void checkCount(EntityType<?> type, int expected) {
        long found = this.level.getEntities((Entity) null, this.pool()).stream()
                .filter(entity -> entity.getType() == type).count();
        check(found == expected, () -> found + " of " + type + " are in the pool, not " + expected);
    }

    private boolean hasTurns(Crew crew) {
        return this.trace.riders(crew.boat).equals(List.of(crew.cow.getUUID(), crew.pig.getUUID()));
    }

    private Crew crew() {
        return Objects.requireNonNull(this.crew, "there is no boat yet");
    }

    private Crew neighbour() {
        return Objects.requireNonNull(this.neighbour, "there is no other boat yet");
    }

    private Crew addCrew(Vec3 spot) {
        Vec3 position = spot.add(Vec3.atLowerCornerOf(this.corner()));
        Boat boat = this.add(EntityTypes.OAK_BOAT, position);
        Entity cow = this.add(EntityTypes.COW, position);
        Entity pig = this.add(EntityTypes.PIG, position);
        check(cow.startRiding(boat) && pig.startRiding(boat), "a rider did not get on");
        return new Crew(boat, cow, pig);
    }

    private <T extends Entity> T add(EntityType<T> type, Vec3 position) {
        T entity = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        entity.snapTo(position, 0, 0);
        check(this.level.addFreshEntity(entity), () -> entity + " was not added");
        return entity;
    }

    private void build() {
        this.fill(FIRST_WALL, LAST_WALL, WALL_HEIGHT, Blocks.STONE.defaultBlockState());
        this.fill(FIRST_WALL + 1, LAST_WALL - 1, WALL_HEIGHT, Blocks.AIR.defaultBlockState());
        this.fill(FIRST_WALL + 1, LAST_WALL - 1, 1, Blocks.WATER.defaultBlockState());
    }

    private void fill(int first, int last, int height, BlockState state) {
        for (BlockPos pos : BlockPos.betweenClosed(this.corner().offset(first, 0, first),
                this.corner().offset(last, height - 1, last))) {
            this.level.setBlockAndUpdate(pos, state);
        }
    }

    /** With some room above it. */
    private AABB pool() {
        return AABB.encapsulatingFullBlocks(this.corner().offset(FIRST_WALL, 0, FIRST_WALL),
                this.corner().offset(LAST_WALL, WALL_HEIGHT + 1, LAST_WALL));
    }

    /** Of the chunk, on the ground. */
    private BlockPos corner() {
        return CHUNK.getBlockAt(0, this.level.getMinY() + GROUND_LAYERS, 0);
    }

    private boolean isTicking() {
        return this.level.isPositionEntityTicking(this.corner());
    }
}
