package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.action.ReadyActions;
import com.synsenetwork.vanadium.action.ReadyActionsAccess;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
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
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player on a TCP connection walks over dry ground, and the server thread takes what holds them and that they are dry
 * from their turns. It is the block that vanilla finds. Once the floor, a fluid, a boat or a teleport has come between
 * the answer and the move, none of it counts, and a move that is too fast is refused as ever.
 *
 * <p>Like {@link OrderedMoveChecks} each step changes the world after the turns have answered, and then lets
 * {@link ReadyActions} go on with the connection, all at the end of one tick.
 */
final class PlayerFootingChecks {
    private static final String WALKER = "FootingWalker";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, in the chunk 2, 6. All blocks that the moves depend on are in one section. */
    private static final Vec3 START = new Vec3(36.25, 0, 104.5);
    private static final Vec3 TELEPORTED = new Vec3(36.25, 0, 108.5);

    /** The last move ends on the border to the column before it. Vanilla takes this one if both are equally near. */
    private static final BlockPos END_COLUMN = new BlockPos(37, 0, 104);

    /** From the first move's end it is less than a step away, and the first move doesn't get near it. */
    private static final Vec3 BOAT = new Vec3(37.65, 0, 104.5);

    /** In blocks along x. It adds up without rounding, so positions can be compared exactly. */
    private static final double STEP = 0.25;
    private static final int MOVES = 3;

    /** A move on the ground has vanilla look for its support this often. */
    private static final int SUPPORT_SEARCHES = 2;

    /** In blocks. Vanilla allows 10 for one move in a tick, and about 14 if there was another one. */
    private static final double TOO_FAR = 16;

    /** How far below the feet {@code Entity.checkSupportingBlock} looks, in blocks. */
    private static final double SUPPORT_DEPTH = 1.0E-6;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final Field AWAITED_POSITION =
            Reflection.field(ServerGamePacketListenerImpl.class, "awaitingPositionFromClient");

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ReadyActions ready;
    private final int groundY;
    private final Vec3 start;
    private final BlockPos endColumn;

    private TestClient client;

    /** From {@link #isOnline} on. */
    private ServerPlayer player;

    /** From before the last walk. */
    private MovementProgress before;

    PlayerFootingChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.ready = ((ReadyActionsAccess) server).vanadium$readyActions();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.start = START.add(0, this.groundY, 0);
        this.endColumn = END_COLUMN.above(this.groundY);
    }

    void schedule(TickedChecks checks) {
        checks.then("player footing: connect", () ->
                this.client = TestClient.connect(WALKER, this.server.getPort(), this.server.registryAccess()));
        checks.await("player footing: in the game", LIMIT, this::isOnline);

        this.scheduleStep(checks, "walk on dry ground", this::walkOnDryGround);
        this.scheduleStep(checks, "the floor goes after the answers", this::walkOverNewHole);
        this.scheduleStep(checks, "water comes after the answers", this::walkIntoNewWater);
        this.scheduleStep(checks, "a boat comes after the answers", this::walkIntoNewBoat);
        this.scheduleStep(checks, "a teleport comes after the answers", this::walkBeforeTeleport);
        this.scheduleStep(checks, "a move is too fast", this::moveTooFast);
        // What was refused before must not keep the player from the answers.
        this.scheduleStep(checks, "walk again", this::walkOnDryGround);

        checks.then("player footing: disconnect", () -> this.client.close());
    }

    /** Runs a step once the player is at the start, where their moves need neither a tick nor terrain. */
    private void scheduleStep(TickedChecks checks, String name, Runnable step) {
        checks.then("player footing: to the start, as " + name, () -> {
            this.player.setGameMode(GameType.SURVIVAL);
            this.teleport(this.start);
        });
        checks.await("player footing: at the start, as " + name, LIMIT, () ->
                this.isAtStart() && this.isTerrainCaptured());
        checks.then("player footing: " + name, step);
    }

    private boolean isOnline() {
        ServerPlayer found = this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getPlainTextName().equals(WALKER)).findFirst().orElse(null);
        this.client.view().checkConnected();
        if (found == null || this.client.view().status() != ClientView.Status.READY) {
            return false;
        }
        this.player = found;
        return true;
    }

    private void teleport(Vec3 to) {
        check(this.player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), "the walker was not placed");
    }

    /** Confirmed, too: until then the server ignores all moves. */
    private boolean isAtStart() {
        this.client.view().checkConnected();
        return this.player.position().equals(this.start)
                && this.client.view().placement().position().equals(this.start)
                && Reflection.get(AWAITED_POSITION, this.player.connection) == null
                && this.player.connection.hasClientLoaded() && PlayerMovement.of(this.player) != null;
    }

    /** Asks for the terrain, too. */
    private boolean isTerrainCaptured() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation");
        Plan plan = vanadium.publications().newPlan();
        return simulation.columns().view(plan).section(SectionPos.blockToSectionCoord(this.endColumn.getX()),
                SectionPos.blockToSectionCoord(this.endColumn.getY()),
                SectionPos.blockToSectionCoord(this.endColumn.getZ())) != null;
    }

    private Vec3 afterSteps(int steps) {
        return this.start.add(steps * STEP, 0, 0);
    }

    private MovementProgress progress() {
        return Objects.requireNonNull(PlayerMovement.of(this.player), "the walker's moves get no turns").progress();
    }

    /** Sends the walk and waits for its turns alone. The live player stays at the start. */
    private void walkUntilAnswered() {
        this.before = this.progress();
        for (int i = 1; i <= MOVES; i++) {
            this.client.move(this.afterSteps(i), 0, 0, true);
        }
        Threads.await(() -> this.progress().solved() - this.before.solved() >= MOVES, () ->
                "turns did not work the walk out: from " + this.before + " to " + this.progress());
        check(this.player.position().equals(this.start), "the live player moved on a worker");
    }

    /** What the server thread does between two tasks, until vanilla has handled so many moves with either outcome. */
    private void awaitHandled(Vec3 end, long corrected) {
        Threads.await(() -> {
            this.ready.runNext();
            return this.player.position().equals(end)
                    && this.progress().corrected() - this.before.corrected() == corrected;
        }, () -> "the walker is at " + this.player.position() + " and not at " + end + ", from " + this.before + " to "
                + this.progress());
    }

    /** Checks how many searches after a move the turns' answers have replaced since {@link #before}. */
    private void checkReplaced(long supported, long dry) {
        MovementProgress now = this.progress();
        check(now.supported() - this.before.supported() == supported && now.dry() - this.before.dry() == dry,
                () -> "not " + supported + " searches for support and " + dry + " for fluids were replaced: from "
                        + this.before + " to " + now);
    }

    /** Vanilla's own search, for where the player is now. */
    private Optional<BlockPos> vanillaSupport() {
        AABB box = this.player.getBoundingBox();
        return this.level.findSupportingBlock(this.player, new AABB(box.minX, box.minY - SUPPORT_DEPTH, box.minZ,
                box.maxX, box.minY, box.maxZ));
    }

    private void checkSupport(@Nullable BlockPos expected) {
        Optional<BlockPos> support = this.player.mainSupportingBlockPos;
        check(support.equals(Optional.ofNullable(expected)) && support.equals(this.vanillaSupport()),
                () -> "the walker stands on " + support + " instead of " + expected + ", and vanilla finds "
                        + this.vanillaSupport());
    }

    private int walkedCentimetres() {
        return this.player.getStats().getValue(Stats.CUSTOM.get(Stats.WALK_ONE_CM));
    }

    private void walkOnDryGround() {
        int walked = this.walkedCentimetres();
        this.walkUntilAnswered();
        this.awaitHandled(this.afterSteps(MOVES), 0);

        MovementProgress now = this.progress();
        check(now.applied() - this.before.applied() == MOVES, () -> "not all moves were made with an answer: from "
                + this.before + " to " + now);
        this.checkReplaced(MOVES * SUPPORT_SEARCHES, MOVES);
        this.checkSupport(this.endColumn.below());
        check(this.player.onGround() && !this.player.isInWater(), "the walker does not stand on dry ground");
        check(this.walkedCentimetres() - walked == Math.round(MOVES * STEP * 100), "the walk is not in the statistics");

        // All but those with a footstep, and the walk is too short for one in each move.
        long undisturbed = now.undisturbed() - this.before.undisturbed();
        check(undisturbed > 0 && undisturbed <= MOVES,
                () -> "one look at the entities was enough for " + undisturbed + " of " + MOVES + " moves");
    }

    /** The block that the answers name is gone, and the walker reaches no other one. */
    private void walkOverNewHole() {
        this.walkUntilAnswered();
        BlockPos floor = this.endColumn.below();
        Block coveredFloor = this.level.getBlockState(floor).getBlock();
        BlockPos west = floor.west();
        Block coveredWest = this.level.getBlockState(west).getBlock();
        this.setBlock(floor, Blocks.AIR);
        this.setBlock(west, Blocks.AIR);
        try {
            this.awaitHandled(this.afterSteps(MOVES), 0);
            this.checkReplaced(0, 0);
            this.checkSupport(null);
        } finally {
            this.setBlock(west, coveredWest);
            this.setBlock(floor, coveredFloor);
        }
    }

    /** Taken away again before it can flow. */
    private void walkIntoNewWater() {
        this.walkUntilAnswered();
        this.setBlock(this.endColumn, Blocks.WATER);
        try {
            this.awaitHandled(this.afterSteps(MOVES), 0);
            this.checkReplaced(0, 0);
            check(this.player.isInWater(), "the walker does not notice the water");
        } finally {
            this.setBlock(this.endColumn, Blocks.AIR);
        }
    }

    /** No block has changed, so the first move still counts. The second one is refused and the third one ignored. */
    private void walkIntoNewBoat() {
        this.walkUntilAnswered();
        Boat boat = Objects.requireNonNull(EntityTypes.OAK_BOAT.create(this.level, EntitySpawnReason.COMMAND));
        boat.snapTo(BOAT.add(0, this.groundY, 0), 0, 0);
        check(this.level.addFreshEntity(boat), "the boat was not added");
        try {
            this.awaitHandled(this.afterSteps(1), MOVES - 1);
            check(this.progress().obstructed() - this.before.obstructed() == 1, "the boat was not in the way");
            this.checkReplaced(SUPPORT_SEARCHES, 1);
            check(!this.player.getBoundingBox().intersects(boat.getBoundingBox()), "the walker is in the boat");
        } finally {
            boat.discard();
        }
    }

    private void walkBeforeTeleport() {
        this.walkUntilAnswered();
        Vec3 destination = TELEPORTED.add(0, this.groundY, 0);
        this.teleport(destination);
        this.awaitHandled(destination, MOVES);
        this.checkReplaced(0, 0);
        check(this.progress().applied() == this.before.applied(), "an answer from before the teleport was used");
    }

    private void moveTooFast() {
        this.before = this.progress();
        this.client.move(this.start.add(0, 0, -TOO_FAR), 0, 0, true);
        this.awaitHandled(this.start, 1);
        this.checkReplaced(0, 0);
        check(this.progress().applied() == this.before.applied(), "the move that is too fast had an answer");
    }

    private void setBlock(BlockPos pos, Block block) {
        check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), () -> block + " was not placed");
    }
}
