package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntityTeleported;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.StrollTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow strolls to a place straight behind a wall that it can't jump over. Its own turns have to find the way around
 * the wall on the published terrain. Both clients must see the detour and its end. Each position they see has
 * to come from a published turn. {@link StrollTrace} sets only the destination.
 */
final class NavigationChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /**
     * In blocks from the floor: in view of both players, wherever the other checks leave them, but further away than
     * {@link #IDLE_DISTANCE}. Everything here is in the chunk 4, 0.
     */
    private static final Vec3 COW = new Vec3(68.5, 0, 8.5);

    /** How far from there the stroll ends, in blocks along x. */
    private static final int STROLL_BLOCKS = 8;

    /** The wall's ends, across the straight way. A cow jumps over one block, but not over two. */
    private static final BlockPos WALL_START = new BlockPos(72, 0, 5);
    private static final BlockPos WALL_END = new BlockPos(72, 1, 11);

    /** Vanilla's distance to the nearest player from which a mob becomes idle, in blocks. */
    private static final double IDLE_DISTANCE = 32.0;

    /** An idle cow begins no stroll, but ends one. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** A way ends one block before the target at most, and the cow a little before or after that. Along each axis. */
    private static final double REACHED_DISTANCE = 1.5;

    /** More than a cow walks or jumps in a turn, in blocks. */
    private static final double MAX_TURN_MOVE = 0.5;

    /** For blocks that the cow only touches, in blocks. */
    private static final double TOUCH_TOLERANCE = 1.0E-5;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);

    /** The way takes about 10 s. */
    private static final Duration WALK_LIMIT = Duration.ofSeconds(60);

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final Vec3 start;
    private final BlockPos wallStart;
    private final BlockPos wallEnd;
    private final AABB wall;
    private final Cow cow;

    /** From {@link #addCow} on. */
    private StrollTrace stroll;
    private List<ClientView> views = List.of();

    /** What the clients are asked about came after these, in the order of {@link #views}. */
    private final long[] marks = new long[2];

    NavigationChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.start = COW.add(0, groundY, 0);
        this.wallStart = WALL_START.above(groundY);
        this.wallEnd = WALL_END.above(groundY);
        this.wall = AABB.encapsulatingFullBlocks(this.wallStart, this.wallEnd);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(this.start, 0, 0);
        this.cow.setNoActionTime(IDLE_TICKS);
    }

    /** After {@link ContactChecks}, which leaves the place and the gate free, with the same clients. */
    void schedule(TickedChecks checks) {
        checks.await("navigation: the cow's place ticks entities", TURN_LIMIT, () ->
                this.level.isPositionEntityTicking(this.cow.blockPosition()));
        checks.then("navigation: build a wall", () -> this.fillWall(Blocks.STONE.defaultBlockState()));
        checks.await("navigation: turns can read the wall", TURN_LIMIT, this::isWallPublished);
        checks.then("navigation: add a cow", this::addCow);
        checks.await("navigation: the cow has turns of its own, and the clients see it", TURN_LIMIT, () ->
                this.stroll.isAdopted() && this.seenByAll(view -> this.isSeenAt(view, this.start)));

        checks.await("navigation: send the cow behind the wall", TURN_LIMIT, () -> {
            check(this.cow.position().equals(this.start), "the cow moved before its stroll");
            this.mark();
            return this.stroll.begin(STROLL_BLOCKS, 0);
        });
        checks.await("navigation: the cow walks", TURN_LIMIT, () -> {
            this.checkOwned();
            return this.stroll.steps().stream().anyMatch(StrollTrace.Step::walking);
        });
        checks.await("navigation: the cow has stopped, also for the clients", WALK_LIMIT, () -> {
            this.checkOwned();
            return this.hasStopped();
        });
        checks.then("navigation: the cow went around the wall", this::checkWay);
        checks.then("navigation: the clients saw it go there", () -> this.views.forEach(this::checkSeen));

        checks.then("navigation: remove the cow and the wall", () -> {
            this.simulation().mobs().setGate(TurnGate.OPEN);
            this.cow.discard();
            this.fillWall(Blocks.AIR.defaultBlockState());
        });
        checks.await("navigation: the clients have removed the cow", TURN_LIMIT, () -> this.seenByAll(view ->
                view.entity(this.cow.getId()) == null));
    }

    private void fillWall(BlockState state) {
        for (BlockPos block : BlockPos.betweenClosed(this.wallStart, this.wallEnd)) {
            check(this.level.setBlockAndUpdate(block.immutable(), state), () -> "no block was changed at " + block);
        }
    }

    /** Reading asks for what is missing, so this comes true by itself. */
    private boolean isWallPublished() {
        TerrainView terrain = this.simulation().columns().view(this.vanadium().publications().newPlan());
        for (BlockPos block : BlockPos.betweenClosed(this.wallStart, this.wallEnd)) {
            TerrainSection section = terrain.section(SectionPos.blockToSectionCoord(block.getX()),
                    SectionPos.blockToSectionCoord(block.getY()), SectionPos.blockToSectionCoord(block.getZ()));
            if (section == null) {
                return false;
            }
            check(section.block(block.getX(), block.getY(), block.getZ()).shape() == CollisionShape.FULL_BLOCK,
                    () -> "the published terrain has no wall at " + block);
        }
        return true;
    }

    private void addCow() {
        this.views = this.independence.clients().stream().map(TestClient::view).toList();
        check(this.views.size() == this.marks.length, "the clients are not connected");
        check(this.level.getNearestPlayer(this.cow, IDLE_DISTANCE) == null, "a player keeps the cow from idling");

        this.stroll = new StrollTrace(this.vanadium(), this.simulation(), this.cow);
        check(this.level.addFreshEntity(this.cow), "the cow was not added");
    }

    /** In every tick, because vanilla could have the cow for a while and give it back. */
    private void checkOwned() {
        check(this.stroll.isStillAdopted(), () -> "vanilla got the cow back at " + this.cow.position());
    }

    /** Its turns have ended the stroll and it no longer slides: the live cow and the clients have caught up. */
    private boolean hasStopped() {
        StrollTrace.Step last = this.stroll.steps().getLast();
        return !last.walking() && last.onGround() && this.cow.position().distanceTo(last.position()) < SAME_PLACE
                && this.seenByAll(view -> this.isSeenAt(view, last.position()));
    }

    /** Looks at every pose that was published, so nothing can have happened between two ticks. */
    private void checkWay() {
        List<StrollTrace.Step> steps = this.stroll.steps();
        boolean followedWay = false;
        boolean passedWall = false;
        Vec3 before = this.start;
        for (StrollTrace.Step step : steps) {
            Vec3 position = step.position();
            check(step.worker() != this.server.getRunningThread(), "the server thread ran a turn of the cow");
            check(position.distanceTo(before) < MAX_TURN_MOVE, () -> "the cow was put at " + position);
            check(position.y >= this.start.y - TOUCH_TOLERANCE, () -> "the cow fell through the floor at " + position);

            AABB box = this.boxAt(position);
            check(!box.intersects(this.wall), () -> "the cow was in the wall at " + position);
            followedWay |= step.onDetour();
            passedWall |= box.maxX > this.wall.minX && box.minX < this.wall.maxX && this.isBeside(position);
            before = position;
        }
        check(followedWay, "the cow never followed a way that a search had found");
        check(passedWall, "the cow did not pass the wall at one of its ends");

        Vec3 target = this.start.add(STROLL_BLOCKS, 0, 0);
        Vec3 end = before;
        check(Math.abs(end.x - target.x) < REACHED_DISTANCE && Math.abs(end.z - target.z) < REACHED_DISTANCE
                && Math.abs(end.y - target.y) < TOUCH_TOLERANCE, () -> "the stroll to " + target + " ended at " + end);
    }

    /** A client may miss some poses, but gets no others. */
    private void checkSeen(ClientView view) {
        long mark = this.marks[this.views.indexOf(view)];
        int id = this.cow.getId();
        check(view.find(mark, EntityTeleported.class, teleport -> teleport.entity() == id) == null,
                "a client saw the cow teleport");

        List<StrollTrace.Step> steps = this.stroll.steps();
        boolean sawDetour = false;
        for (EntityMoved move : view.since(mark, EntityMoved.class)) {
            if (move.entity() != id) {
                continue;
            }
            Vec3 position = move.position();
            check(move.absolute(), "a client got a move of the cow from vanilla");
            check(position.distanceTo(this.start) < SAME_PLACE || steps.stream().anyMatch(step ->
                    step.position().distanceTo(position) < SAME_PLACE),
                    () -> "a client saw the cow at " + position + ", where no turn has put it");
            sawDetour |= this.isBeside(position);
        }
        check(sawDetour, "a client did not see the cow's way around the wall");
    }

    /** Whether the cow is beyond one of the wall's ends, and so off the straight way. */
    private boolean isBeside(Vec3 position) {
        AABB box = this.boxAt(position);
        return box.maxZ <= this.wall.minZ || box.minZ >= this.wall.maxZ;
    }

    /** The cow's box there, a little smaller, so that it doesn't reach into what it touches. */
    private AABB boxAt(Vec3 position) {
        return this.cow.getBoundingBox().move(position.subtract(this.cow.position())).deflate(TOUCH_TOLERANCE);
    }

    private boolean isSeenAt(ClientView view, Vec3 position) {
        KnownEntity seen = view.entity(this.cow.getId());
        return seen != null && seen.position().distanceTo(position) < SAME_PLACE;
    }

    private VanadiumServer vanadium() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }

    private void mark() {
        for (int i = 0; i < this.marks.length; i++) {
            this.marks[i] = this.views.get(i).mark();
        }
    }

    /** Whether it holds for both clients, which must be connected. */
    private boolean seenByAll(Predicate<ClientView> condition) {
        boolean seen = true;
        for (ClientView view : this.views) {
            view.checkConnected();
            seen &= condition.test(view);
        }
        return seen;
    }
}
