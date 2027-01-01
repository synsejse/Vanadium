package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.poi.ProbeGate;
import com.synsenetwork.vanadium.poi.VillagerWalks;
import com.synsenetwork.vanadium.poi.WalkProgress;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A villager is sent through a walled lane while the search for its way is held on a worker. It ticks on and keeps its
 * walk target, and its neighbour gets to its own. No held answer counts once the goal has changed, the way is blocked,
 * or the villager has walked on, been unloaded or died. A route that is blocked during the walk is replaced as well.
 */
final class VillagerWalkChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build, and from all players. */
    private static final ChunkPos CHUNK = new ChunkPos(-30, 120);

    /** In the chunk, on both axes: walls along its border, and one between the lanes at this z. */
    private static final int LAST = 15;
    private static final int PARTITION_Z = 8;
    private static final int WALL_HEIGHT = 2;

    /** Across the villager's lane except for its last row, and so across the straight way. */
    private static final int BARRIER_X = 8;
    private static final int BARRIER_LAST_Z = 6;

    /** In the chunk. The last one is off the straight way between the others, and far enough to need its own search. */
    private static final int WEST_X = 2;
    private static final int EAST_X = 13;
    private static final int LANE_Z = 4;
    private static final int NEIGHBOUR_LANE_Z = 12;
    private static final int ASIDE_X = 6;
    private static final int ASIDE_Z = 6;

    /** So far from the western end the villager is on its way, but not yet at the barrier. In blocks. */
    private static final int UNDER_WAY = 2;

    private static final float SPEED = 0.5F;
    private static final int CLOSE_ENOUGH = 1;

    /** A villager can slide on for a moment after it has arrived. In blocks along the axes together. */
    private static final int ARRIVED = 2;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 120;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_villager_walk_checks", "release");

    /** Holds the first way that is found for one villager, and lets all others pass. */
    private static final class HeldWalk implements ProbeGate {
        private final UUID villager;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldWalk(UUID villager) {
            this.villager = villager;
        }

        @Override
        public void found(UUID villager) {
            if (!villager.equals(this.villager) || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held walk was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held walk was interrupted", e);
            }
        }
    }

    private final ServerLevel level;
    private final BlockPos west;
    private final BlockPos east;
    private final BlockPos aside;

    /** Of the current part. */
    private HeldWalk hold = new HeldWalk(new UUID(0, 0));
    private WalkProgress before = new WalkProgress(0, 0, 0, 0, 0);
    private int ticksBefore;

    /** Another object after its chunk has come back. */
    private @Nullable Villager villager;
    private @Nullable Villager neighbour;

    VillagerWalkChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.west = this.at(WEST_X, LANE_Z);
        this.east = this.at(EAST_X, LANE_Z);
        this.aside = this.at(ASIDE_X, ASIDE_Z);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    private BlockPos at(int x, int z) {
        return CHUNK.getBlockAt(x, this.level.getMinY() + GROUND_LAYERS, z);
    }

    /** Needs no client. Has a gate of its own, and opens it at the end. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("walks: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("walks: the chunk ticks entities", LIMIT, () -> this.level.isPositionEntityTicking(this.west));
        checks.then("walks: build two lanes", () -> this.fillWalls(Blocks.STONE));

        this.scheduleNeighbour(checks);
        this.scheduleChangedGoal(checks);
        this.scheduleObsoleteWay(checks);
        this.scheduleBlockedRoute(checks);
        this.scheduleChangedGoalUnderWay(checks);
        this.scheduleUnload(checks);
        this.scheduleDeath(checks);

        checks.then("walks: remove the lanes and let the chunk go", () -> {
            this.walks().setGate(ProbeGate.OPEN);
            this.fillBarrier(Blocks.AIR);
            this.fillWalls(Blocks.AIR);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    private void scheduleNeighbour(TickedChecks checks) {
        checks.then("held walk: add a villager", () -> this.villager = this.addVillager(this.west));
        this.holdWalk(checks, "held walk", this.west, this.east);
        checks.then("held walk: add a neighbour with a way of its own", () -> {
            this.ticksBefore = this.villager().tickCount;
            Villager second = this.addVillager(this.at(WEST_X, NEIGHBOUR_LANE_Z));
            this.neighbour = second;
            send(second, this.at(EAST_X, NEIGHBOUR_LANE_Z));
        });
        checks.await("held walk: the neighbour gets there meanwhile", LIMIT, () -> {
            this.checkWaiting(this.east);
            check(isNear(this.villager(), this.west), "the villager has left without a way");
            return isNear(Objects.requireNonNull(this.neighbour), this.at(EAST_X, NEIGHBOUR_LANE_Z));
        });
        checks.then("held walk: the villager ticked on", () -> {
            check(this.villager().tickCount > this.ticksBefore, "the villager didn't tick while its search was held");
            // From here on all counts are the villager's.
            Objects.requireNonNull(this.neighbour).discard();
        });
    }

    /** The search for the new goal overtakes the held one, whose answer nobody takes. */
    private void scheduleChangedGoal(TickedChecks checks) {
        checks.then("changed goal: send the villager elsewhere", () -> {
            this.before = this.walks().progress();
            send(this.villager(), this.aside);
        });
        this.awaitArrival(checks, "changed goal: the villager gets there while the old search is held", this.aside);
        checks.then("changed goal: release the old search", () -> {
            this.checkHeldTurn();
            check(this.walks().progress().dropped() > this.before.dropped(), "the old search wasn't dropped");
            this.hold.released.countDown();
        });
    }

    private void scheduleObsoleteWay(TickedChecks checks) {
        this.holdWalk(checks, "obsolete way", this.west, this.east);
        checks.then("obsolete way: block it and release the search", () -> {
            this.before = this.walks().progress();
            this.fillBarrier(Blocks.STONE);
            this.hold.released.countDown();
        });
        this.awaitRefused(checks, "obsolete way");
        this.awaitArrival(checks, "obsolete way: the villager finds the one around the barrier", this.east);
    }

    private void scheduleBlockedRoute(TickedChecks checks) {
        checks.then("blocked route: remove the barrier", () -> this.fillBarrier(Blocks.AIR));
        this.beginWalk(checks, "blocked route");
        checks.then("blocked route: put the barrier in front of the villager", () -> {
            this.before = this.walks().progress();
            this.fillBarrier(Blocks.STONE);
        });
        checks.await("blocked route: the villager leaves the route", LIMIT, () -> {
            check(targetOf(this.villager()) != null, "the villager has given up");
            return this.walks().progress().interrupted() > this.before.interrupted();
        });
        this.awaitArrival(checks, "blocked route: the villager gets around the barrier", this.east);
    }

    /** The villager goes on along its old way, and still wants to go to the new goal when that one ends. */
    private void scheduleChangedGoalUnderWay(TickedChecks checks) {
        checks.then("new goal under way: remove the barrier", () -> this.fillBarrier(Blocks.AIR));
        this.beginWalk(checks, "new goal under way");
        checks.then("new goal under way: send the villager back", () -> {
            check(!this.walks().isSearching(this.villager()), "the villager searches during an undisturbed walk");
            this.hold(this.west);
        });
        this.awaitHeld(checks, "new goal under way", this.west);
        checks.await("new goal under way: the old way ends meanwhile", LIMIT, () -> {
            this.checkWaiting(this.west);
            return isNear(this.villager(), this.east)
                    && !this.villager().getBrain().hasMemoryValue(MemoryModuleType.PATH);
        });
        checks.then("new goal under way: release the search", () -> {
            this.before = this.walks().progress();
            this.hold.released.countDown();
        });
        // That way begins where the villager was when it was sent back.
        this.awaitRefused(checks, "new goal under way");
        this.awaitArrival(checks, "new goal under way: the villager gets back", this.west);
    }

    private void scheduleUnload(TickedChecks checks) {
        this.holdWalk(checks, "unload", this.west, this.east);
        checks.then("unload: let the chunk go", () -> {
            this.before = this.walks().progress();
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
        checks.await("unload: the villager and its search are gone", LIMIT, () -> this.villager().isRemoved()
                && this.level.getEntity(this.villager().getUUID()) == null
                && !this.walks().isSearching(this.villager()));
        checks.then("unload: release the search and load the chunk again", () -> {
            this.checkHeldTurn();
            check(this.walks().progress().dropped() > this.before.dropped(), "the search wasn't dropped");
            this.hold.released.countDown();
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
        });
        checks.await("unload: the villager is there again", LIMIT, () -> {
            if (!this.level.isPositionEntityTicking(this.west)
                    || !(this.level.getEntity(this.villager().getUUID()) instanceof Villager loaded)) {
                return false;
            }
            check(loaded != this.villager(), "the chunk never unloaded");
            this.villager = loaded;
            return true;
        });
        checks.await("unload: it finds ways again", LIMIT, () -> this.isReadyAt(this.east));
    }

    private void scheduleDeath(TickedChecks checks) {
        this.holdWalk(checks, "death", this.east, this.west);
        checks.then("death: kill the villager", () -> {
            this.before = this.walks().progress();
            this.villager().kill(this.level);
            check(!this.villager().isAlive(), "the villager has survived");
        });
        checks.await("death: its search is dropped while it is held", LIMIT, () ->
                this.walks().progress().dropped() > this.before.dropped());
        checks.then("death: release the search", () -> {
            this.checkHeldTurn();
            check(!this.walks().isSearching(this.villager()), "a dead villager searches");
            this.hold.released.countDown();
        });
    }

    /** Sends the villager off once it is at one place and does nothing else, and holds the search for its way. */
    private void holdWalk(TickedChecks checks, String part, BlockPos from, BlockPos goal) {
        checks.await(part + ": send the villager off", LIMIT, () -> {
            if (!this.isReadyAt(from)) {
                return false;
            }
            this.hold(goal);
            return true;
        });
        this.awaitHeld(checks, part, goal);
    }

    private void hold(BlockPos goal) {
        this.hold = new HeldWalk(this.villager().getUUID());
        this.walks().setGate(this.hold);
        send(this.villager(), goal);
    }

    private void awaitHeld(TickedChecks checks, String part, BlockPos goal) {
        checks.await(part + ": its way is held", LIMIT, () -> this.hold.worker.get() != null);
        checks.then(part + ": a worker of Vanadium has found it", () -> {
            this.checkHeldTurn();
            this.checkWaiting(goal);
        });
    }

    /** Lets the villager walk east from the western end, until it is between that and the barrier's place. */
    private void beginWalk(TickedChecks checks, String part) {
        checks.await(part + ": send the villager east", LIMIT, () -> {
            if (!this.isReadyAt(this.west)) {
                return false;
            }
            send(this.villager(), this.east);
            return true;
        });
        checks.await(part + ": the villager is under way", LIMIT, () ->
                this.villager().getBlockX() >= this.west.getX() + UNDER_WAY
                        && this.villager().getBrain().hasMemoryValue(MemoryModuleType.PATH));
        checks.then(part + ": it is still in front of the barrier's place", () ->
                check(this.villager().getBlockX() < this.at(BARRIER_X, LANE_Z).getX() - 1,
                        () -> "the villager is at " + this.villager().position()));
    }

    /** Fails if the villager wants to go elsewhere before it is there. */
    private void awaitArrival(TickedChecks checks, String label, BlockPos goal) {
        checks.await(label, LIMIT, () -> {
            if (isNear(this.villager(), goal)) {
                return true;
            }
            BlockPos target = targetOf(this.villager());
            check(goal.equals(target), () -> "the villager at " + this.villager().position() + " wants to go to "
                    + target + " instead of " + goal);
            return false;
        });
    }

    private void awaitRefused(TickedChecks checks, String part) {
        checks.await(part + ": the answer is refused", LIMIT, () -> {
            WalkProgress now = this.walks().progress();
            if (now.refused() > this.before.refused()) {
                return true;
            }
            check(now.found() == this.before.found(), "the villager follows an old answer");
            return false;
        });
    }

    /** The villager wants to go there, and its search isn't over. */
    private void checkWaiting(BlockPos goal) {
        check(goal.equals(targetOf(this.villager())), "the villager has lost its walk target during the search");
        check(this.walks().isSearching(this.villager()), "nobody searches for the villager's way");
    }

    private void checkHeldTurn() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == this.hold.worker.get()),
                "the way isn't held in a turn");
    }

    /**
     * Whether the villager is there, with neither a walk nor a search, which a new target near the old one would keep.
     * It may stroll elsewhere by itself in between, and is sent there again.
     */
    private boolean isReadyAt(BlockPos place) {
        if (!isNear(this.villager(), place)) {
            if (!place.equals(targetOf(this.villager()))) {
                send(this.villager(), place);
            }
            return false;
        }
        return !this.walks().isSearching(this.villager())
                && !this.villager().getBrain().hasMemoryValue(MemoryModuleType.PATH);
    }

    private static boolean isNear(Villager villager, BlockPos place) {
        return villager.blockPosition().distManhattan(place) <= ARRIVED;
    }

    private static @Nullable BlockPos targetOf(Villager villager) {
        WalkTarget target = villager.getBrain().getMemory(MemoryModuleType.WALK_TARGET).orElse(null);
        return target == null ? null : target.getTarget().currentBlockPosition();
    }

    private static void send(Villager villager, BlockPos goal) {
        villager.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(goal, SPEED, CLOSE_ENOUGH));
    }

    private Villager addVillager(BlockPos place) {
        Villager created = Objects.requireNonNull(EntityTypes.VILLAGER.create(this.level, EntitySpawnReason.COMMAND));
        created.snapTo(place.getX() + 0.5, place.getY(), place.getZ() + 0.5, 0, 0);
        check(this.level.addFreshEntity(created), "a villager was not added");
        return created;
    }

    private void fillWalls(Block block) {
        for (int x = 0; x <= LAST; x++) {
            for (int z = 0; z <= LAST; z++) {
                if (x == 0 || x == LAST || z == 0 || z == LAST || z == PARTITION_Z) {
                    this.fillPost(x, z, block);
                }
            }
        }
    }

    private void fillBarrier(Block block) {
        for (int z = 1; z <= BARRIER_LAST_Z; z++) {
            this.fillPost(BARRIER_X, z, block);
        }
    }

    private void fillPost(int x, int z, Block block) {
        for (int y = 0; y < WALL_HEIGHT; y++) {
            this.level.setBlockAndUpdate(this.at(x, z).above(y), block.defaultBlockState());
        }
    }

    private Villager villager() {
        return Objects.requireNonNull(this.villager, "there is no villager yet");
    }

    private VillagerWalks walks() {
        return Objects.requireNonNull(VillagerWalks.of(this.level), "no workers search for the villagers' walks");
    }
}
