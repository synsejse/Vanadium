package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.player.MovementProgress;
import com.synsenetwork.vanadium.player.PlayerMovement;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A connected player walks on while the server thread stands still at the end of a tick: workers answer every move,
 * and the live player stays where they are. Then the server thread goes on with the same packets. It uses all answers
 * if nothing has changed, none once a block has changed, and ignores the moves if it has teleported the player.
 */
final class PlayerMovementChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** More than a turn answers at once, and together less than the 10 blocks that vanilla allows in a tick. */
    private static final int MOVES = 17;

    /** In blocks. It adds up without rounding, so positions can be compared exactly. */
    private static final double STEP = 0.25;

    /**
     * In blocks from the floor, in the chunk 3, 2. Each walk leads from one of the first two towards the other. All
     * blocks that the moves depend on are in one section.
     */
    private static final Vec3 EAST = new Vec3(54.75, 0, 40.5);
    private static final Vec3 WEST = EAST.subtract(MOVES * STEP, 0, 0);
    private static final Vec3 TELEPORTED = new Vec3(50.5, 0, 44.5);

    /** Only the last move to {@link #EAST} gets there, so the player ends one step before that. */
    private static final BlockPos OBSTACLE = new BlockPos(55, 0, 40);
    private static final Vec3 BEFORE_OBSTACLE = EAST.subtract(STEP, 0, 0);

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** What the server thread made of the moves since an earlier time. The names are {@link MovementProgress}'s. */
    private record Outcome(long applied, long unanswered, long stale, long obstructed, long corrected) {
        static Outcome between(MovementProgress before, MovementProgress now) {
            return new Outcome(now.applied() - before.applied(), now.unanswered() - before.unanswered(),
                    now.stale() - before.stale(), now.obstructed() - before.obstructed(),
                    now.corrected() - before.corrected());
        }

        long total() {
            return this.applied + this.unanswered + this.stale + this.obstructed + this.corrected;
        }
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final int groundY;
    private final BlockPos obstacle;

    /** From {@link #begin} on. */
    private TestClient client;
    private ServerPlayer player;
    private Vec3 home = Vec3.ZERO;

    /** What the client is asked about came after this: where the server has put it since the first walk. */
    private long mark;

    /** From before the last walk. */
    private MovementProgress before;

    PlayerMovementChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.obstacle = OBSTACLE.above(this.groundY);
    }

    /** After the steps of {@link IndependenceChecks}, whose miner it uses and brings back. */
    void schedule(TickedChecks checks) {
        checks.then("player moves: bring the miner to the path", this::begin);
        checks.await("player moves: the miner and the terrain are there", LIMIT, () ->
                this.isAt(this.onGround(EAST)) && this.isTerrainCaptured());

        // The same answers that were given during the pause take the live player all the way.
        checks.then("player moves: walk while the server thread stands still", () -> {
            this.mark = this.client.view().mark();
            this.walk(-STEP);
        });
        this.awaitOutcome(checks, "the answers are used", new Outcome(MOVES, 0, 0, 0, 0), WEST, List.of());

        // Every answer read the section with the block. Vanilla has to find the block, which none of them knows.
        checks.then("player moves: put a block at the end of a walk that is already answered", () -> {
            this.walk(STEP);
            check(this.level.setBlockAndUpdate(this.obstacle, Blocks.STONE.defaultBlockState()),
                    "the obstacle was not placed");
        });
        this.awaitOutcome(checks, "a changed block makes the answers stale", new Outcome(0, 0, MOVES, 0, 1),
                BEFORE_OBSTACLE, List.of(BEFORE_OBSTACLE));

        // The client can only confirm the teleport after the moves, which the server has to ignore until then.
        checks.then("player moves: teleport the player after a walk that is already answered", () -> {
            this.walk(-STEP);
            this.teleport(this.onGround(TELEPORTED));
        });
        this.awaitOutcome(checks, "moves from before a teleport count for nothing",
                new Outcome(0, 0, 0, 0, MOVES), TELEPORTED, List.of(BEFORE_OBSTACLE, TELEPORTED));

        checks.then("player moves: clear the path and bring the miner back", () -> {
            this.level.setBlockAndUpdate(this.obstacle, Blocks.AIR.defaultBlockState());
            this.teleport(this.home);
        });
        checks.await("player moves: the miner is back", LIMIT, () -> this.isAt(this.home));
    }

    private void begin() {
        this.client = this.independence.clients().getFirst();
        int id = this.client.view().player();
        this.player = this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
        check(this.player.level() == this.level && !this.player.hasInfiniteMaterials(),
                "the miner is not in survival mode in the overworld");
        this.home = this.player.position();
        this.teleport(this.onGround(EAST));
    }

    /**
     * Keeps the server thread here, at the end of a tick where it holds no lock, until turns have answered a walk from
     * where the player is. Only workers run turns, and vanilla hasn't handled any of the packets afterwards.
     *
     * @param step along x, in blocks
     */
    private void walk(double step) {
        Vec3 start = this.player.position();
        this.before = this.progress();
        for (int i = 1; i <= MOVES; i++) {
            this.client.move(start.add(i * step, 0, 0), 0, 0, true);
        }
        Threads.await(() -> this.progress().solved() - this.before.solved() >= MOVES, () ->
                "turns did not answer all moves while the server thread stood still: from " + this.before + " to "
                        + this.progress());

        MovementProgress now = this.progress();
        check(now.received() - this.before.received() == MOVES && now.solved() - this.before.solved() == MOVES
                        && now.left() == this.before.left() && now.refused() == this.before.refused(),
                () -> "turns did not answer each move once: from " + this.before + " to " + now);
        check(Outcome.between(this.before, now).total() == 0 && this.player.position().equals(start),
                () -> "the live player moved to " + this.player.position() + " while the server thread stood still");
    }

    /**
     * Waits until the server thread is done with the last walk.
     *
     * @param end    where the live player has to be then, from the floor
     * @param placed where the server has to have put the client since the first walk, from the floor
     */
    private void awaitOutcome(TickedChecks checks, String name, Outcome expected, Vec3 end, List<Vec3> placed) {
        checks.await("player moves: " + name, LIMIT, () -> {
            ClientView view = this.client.view();
            view.checkConnected();
            Outcome outcome = Outcome.between(this.before, this.progress());
            List<Vec3> places = view.since(this.mark, PlayerPlaced.class).stream()
                    .map(place -> place.placement().position()).toList();
            if (outcome.total() < expected.total() || places.size() < placed.size()) {
                return false;
            }

            check(outcome.equals(expected), () -> "the walk ended with " + outcome + " instead of " + expected);
            check(this.player.position().equals(this.onGround(end)),
                    () -> "the walk ended at " + this.player.position() + " instead of " + this.onGround(end));
            check(places.equals(placed.stream().map(this::onGround).toList()),
                    () -> "the server put the client at " + places);
            return true;
        });
    }

    private MovementProgress progress() {
        return Objects.requireNonNull(PlayerMovement.of(this.player), "the miner's moves get no turns").progress();
    }

    /** Asks for the terrain, too. The moves can't wait for it, because only the server thread captures it. */
    private boolean isTerrainCaptured() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        Plan plan = vanadium.publications().newPlan();
        WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation");
        return simulation.columns().view(plan).section(SectionPos.blockToSectionCoord(this.obstacle.getX()),
                SectionPos.blockToSectionCoord(this.obstacle.getY()),
                SectionPos.blockToSectionCoord(this.obstacle.getZ())) != null;
    }

    private void teleport(Vec3 to) {
        check(this.player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), "the miner was not placed");
    }

    private boolean isAt(Vec3 spot) {
        ClientView view = this.client.view();
        view.checkConnected();
        return view.status() == ClientView.Status.READY && view.placement().position().equals(spot)
                && this.player.position().equals(spot);
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }
}
