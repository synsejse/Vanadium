package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.blast.BlastGate;
import com.synsenetwork.vanadium.blast.BlastOrigin;
import com.synsenetwork.vanadium.blast.BlastProgress;
import com.synsenetwork.vanadium.blast.BlastTurns;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Primed TNT on a platform in the air. While the turn that traces its blast is held on a worker, the TNT waits with
 * its fuse burnt down, no block changes, and a cow's turns go on. Then exactly the blocks go that vanilla's own search
 * finds with the same random numbers. Another TNT at the same place explodes while the first one's trace is held, a
 * wall that is built during the trace shields what is behind it, TNT that is removed meanwhile does nothing, and of a
 * pile larger than what is traced at once each explodes once.
 */
final class BlastChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor: the middle of the platform's upper layer. No blast gets from there to the ground. */
    private static final BlockPos PLATFORM = new BlockPos(72, 24, 40);
    private static final int PLATFORM_RADIUS = 4;

    /** From the platform, where a blast reaches nothing. */
    private static final int OUT_OF_REACH = 20;

    /** In blocks from the floor, out of reach as well. */
    private static final Vec3 COW = new Vec3(72.5, 0, 24.5);

    /** By the sum of the coordinates, so that each ray can meet all of them. */
    private static final List<Block> MATERIALS = List.of(Blocks.DIRT, Blocks.STONE, Blocks.OBSIDIAN);

    /** Of these a blast also destroys some in the lower layer. */
    private static final List<Block> SOFT = List.of(Blocks.DIRT);

    /** More than {@link BlastTurns} has traced at once. */
    private static final int PILE = 150;

    private static final int MIN_COW_TURNS = 20;
    private static final float POWER = 4.0F;
    private static final double ITEM_SEARCH = 32.0;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_blast_checks", "release");

    /** Holds the first trace that comes, and lets all others pass. */
    private static final class HeldTrace implements BlastGate {
        private record Held(Thread worker, BlastOrigin origin) {
        }

        private final AtomicReference<@Nullable Held> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicInteger traces = new AtomicInteger();

        @Override
        public void traced(BlastOrigin origin) {
            this.traces.incrementAndGet();
            if (!this.held.compareAndSet(null, new Held(Thread.currentThread(), origin))) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held trace was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held trace was interrupted", e);
            }
        }
    }

    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final BlockPos platform;
    private final Cow cow;
    private final AtomicInteger cowTurns = new AtomicInteger();

    /** Of the current part. */
    private HeldTrace hold = new HeldTrace();
    private BlastProgress before = new BlastProgress(0, 0, 0);
    private List<PrimedTnt> charges = List.of();
    private @Nullable PrimedTnt neighbour;
    private Map<BlockPos, BlockState> expected = Map.of();
    private int cowTurnsBefore;

    /** @param independence has the players who keep the platform's chunk ticking */
    BlastChecks(MinecraftServer server, IndependenceChecks independence) {
        this.independence = independence;
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.platform = PLATFORM.above(groundY);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(COW.add(0, groundY, 0), 0, 0);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    /** After the checks that hold mobs, whose gate it replaces. */
    void schedule(TickedChecks checks) {
        checks.await("the platform's and the cow's chunks tick", LIMIT, () -> {
            this.independence.clients().forEach(client -> client.view().checkConnected());
            return this.level.isPositionEntityTicking(this.platform)
                    && this.level.isPositionEntityTicking(this.cow.blockPosition());
        });
        checks.then("add a cow that has nothing to do with the blasts", () -> {
            UUID cowId = this.cow.getUUID();
            this.simulation().mobs().setGate((mob, _, _) -> {
                if (mob.equals(cowId)) {
                    this.cowTurns.incrementAndGet();
                }
            });
            check(this.level.addFreshEntity(this.cow), "the cow was not added");
        });
        checks.await("the cow has turns of its own", LIMIT, () -> this.cowTurns.get() > 0);

        this.scheduleBlast(checks);
        this.scheduleNeighbour(checks);
        this.scheduleWall(checks);
        this.scheduleRemoval(checks);
        this.schedulePile(checks);
        checks.then("remove the platform, the drops and the cow", this::clear);
    }

    private void scheduleBlast(TickedChecks checks) {
        this.holdTrace(checks, "one blast", MATERIALS);
        checks.await("one blast: the cow goes on while it is traced", LIMIT, () -> {
            this.checkWaiting();
            return this.cowTurns.get() - this.cowTurnsBefore >= MIN_COW_TURNS;
        });
        checks.then("one blast: ask vanilla for its blocks and release the turn", () -> {
            this.expected = this.platformStates();
            int blocks = this.expected.size();
            for (BlockPos pos : this.vanillaTargets()) {
                this.expected.remove(pos);
            }
            check(!this.expected.isEmpty() && this.expected.size() < blocks,
                    () -> "vanilla leaves " + this.expected.size() + " of " + blocks + " blocks, which tells nothing");
            this.hold.released.countDown();
        });
        this.awaitExploded(checks, "one blast");
        checks.then("one blast: the same blocks are gone as in vanilla", () -> {
            this.checkProgress(1);
            Map<BlockPos, BlockState> left = this.platformStates();
            check(left.equals(this.expected), () -> "the blast left " + left.size() + " blocks and vanilla "
                    + this.expected.size() + ", or others");
        });
    }

    /** The second TNT is at the same place, so nothing but a trace of its own lets it go first. */
    private void scheduleNeighbour(TickedChecks checks) {
        String part = "neighbour";
        this.holdTrace(checks, part, SOFT);
        checks.then(part + ": add another TNT beside the one that waits", () -> {
            this.checkWaiting();
            this.neighbour = this.addTnt(this.platform.above());
        });
        checks.await(part + ": it explodes while the first trace is held", LIMIT,
                () -> Objects.requireNonNull(this.neighbour).isRemoved());
        checks.then(part + ": it has left a crater and the first TNT, whose turn is released", () -> {
            this.checkProgress(1);
            check(this.platformStates().size() < platformPositions(this.platform).size(), "it destroyed nothing");
            PrimedTnt first = this.charges.getFirst();
            check(!first.isRemoved() && first.getFuse() == 0, "the first TNT didn't wait for its trace");
            check(this.hold.released.getCount() == 1, "the first trace was not held any more");
            this.hold.released.countDown();
        });
        this.awaitExploded(checks, part);
        checks.then(part + ": each has exploded once", () -> this.checkProgress(2));
    }

    /** What is behind the wall stays as it was, so only the wall itself can tell that the old trace is wrong. */
    private void scheduleWall(TickedChecks checks) {
        String part = "late wall";
        this.holdTrace(checks, part, SOFT);
        checks.then(part + ": make the upper layer obsidian and release the turn", () -> {
            this.checkWaiting();
            check(this.vanillaTargets().stream().anyMatch(this::isInLowerLayer),
                    "the blast doesn't reach the lower layer anyway, which tells nothing");
            for (BlockPos pos : platformPositions(this.platform)) {
                if (!this.isInLowerLayer(pos)) {
                    this.level.setBlockAndUpdate(pos, Blocks.OBSIDIAN.defaultBlockState());
                }
            }
            this.expected = this.platformStates();
            this.hold.released.countDown();
        });
        this.awaitExploded(checks, part);
        checks.then(part + ": the blast was traced again and all of the platform is there", () -> {
            this.checkProgress(1);
            check(this.blasts().progress().refused() > this.before.refused(), "no trace was refused");
            check(this.hold.traces.get() > 1, "a trace of the old platform counted");
            check(this.platformStates().equals(this.expected), "a block went that the late wall shields");
        });
    }

    private boolean isInLowerLayer(BlockPos pos) {
        return pos.getY() == this.platform.getY() - 1 && Math.abs(pos.getX() - this.platform.getX()) <= PLATFORM_RADIUS
                && Math.abs(pos.getZ() - this.platform.getZ()) <= PLATFORM_RADIUS;
    }

    /** Another TNT out of reach explodes meanwhile, and the progress shows when the turn of the first one is done. */
    private void scheduleRemoval(TickedChecks checks) {
        this.holdTrace(checks, "removed TNT", MATERIALS);
        checks.then("removed TNT: remove it and add another far above", () -> {
            this.checkWaiting();
            this.expected = this.platformStates();
            this.charges.getFirst().discard();
            this.charges = List.of(this.addTnt(this.platform.above(OUT_OF_REACH)));
        });
        this.awaitExploded(checks, "removed TNT");
        checks.then("removed TNT: release its turn", () -> this.hold.released.countDown());
        checks.await("removed TNT: its turn is done", LIMIT,
                () -> this.blasts().progress().traced() - this.before.traced() >= 2);
        checks.then("removed TNT: only the other one has exploded", () -> {
            this.checkProgress(1);
            check(this.platformStates().equals(this.expected), "TNT exploded after it was removed");
        });
    }

    private void schedulePile(TickedChecks checks) {
        checks.then("pile of TNT: add it", () -> {
            this.build(MATERIALS);
            this.begin(BlastGate.OPEN);
            List<PrimedTnt> pile = new ArrayList<>();
            for (int i = 0; i < PILE; i++) {
                pile.add(this.addTnt(this.platform.above()));
            }
            this.charges = pile;
        });
        this.awaitExploded(checks, "pile of TNT");
        checks.then("pile of TNT: each has exploded once", () -> {
            this.checkProgress(PILE);
            // Obsidian can shield what is behind it from every blast, so not all of the rest has to be gone.
            Map<BlockPos, BlockState> left = this.platformStates();
            check(left.size() < platformPositions(this.platform).size(), "the pile destroyed nothing");
            check(platformPositions(this.platform).stream().filter(pos -> materialAt(pos, MATERIALS) == Blocks.OBSIDIAN)
                    .allMatch(left::containsKey), "the pile destroyed obsidian");
        });
    }

    /** Afterwards the trace of one TNT on a whole platform of these blocks is held. */
    private void holdTrace(TickedChecks checks, String part, List<Block> materials) {
        checks.then(part + ": add a TNT", () -> {
            this.build(materials);
            this.hold = new HeldTrace();
            this.begin(this.hold);
            this.charges = List.of(this.addTnt(this.platform.above()));
        });
        checks.await(part + ": its trace is held", LIMIT, () -> this.hold.held.get() != null);
        checks.then(part + ": a worker of Vanadium traces it", () -> {
            HeldTrace.Held held = Objects.requireNonNull(this.hold.held.get());
            VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
            check(held.worker() != Thread.currentThread(), "the server thread traced the blast");
            check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == held.worker()),
                    "the blast isn't traced in a turn");
            this.cowTurnsBefore = this.cowTurns.get();
        });
    }

    private void begin(BlastGate gate) {
        this.blasts().setGate(gate);
        this.before = this.blasts().progress();
    }

    private PrimedTnt addTnt(BlockPos pos) {
        PrimedTnt tnt = new PrimedTnt(this.level, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, null);
        tnt.setDeltaMovement(Vec3.ZERO);
        tnt.setNoGravity(true);
        tnt.setFuse(1);
        check(this.level.addFreshEntity(tnt), "a TNT was not added");
        return tnt;
    }

    /** As a save at this moment would have it: it explodes after loading, and nothing has happened yet. */
    private void checkWaiting() {
        PrimedTnt tnt = this.charges.getFirst();
        check(!tnt.isRemoved() && tnt.shouldBeSaved(), "the TNT is gone before its blast");
        check(tnt.getFuse() == 0, () -> "the waiting TNT has a fuse of " + tnt.getFuse());
        check(this.blasts().progress().equals(this.before), "a blast took place while its trace was held");
        check(this.platformStates().size() == platformPositions(this.platform).size(),
                "blocks are gone before the blast");
    }

    private void awaitExploded(TickedChecks checks, String part) {
        checks.await(part + ": it explodes", LIMIT, () -> this.charges.stream().allMatch(Entity::isRemoved));
    }

    /** All of these blasts used what turns had found, each once. */
    private void checkProgress(int blasts) {
        BlastProgress now = this.blasts().progress();
        long handedOver = now.handedOver() - this.before.handedOver();
        check(handedOver == blasts, () -> handedOver + " blasts took place instead of " + blasts);
        check(now.traced() - this.before.traced() >= blasts, "a blast took place that no turn has traced");
    }

    /** What vanilla's search finds in the live level with the random numbers of the held trace. */
    private List<BlockPos> vanillaTargets() {
        BlastOrigin origin = Objects.requireNonNull(this.hold.held.get()).origin();
        ServerExplosion explosion = new ServerExplosion(this.level, this.charges.getFirst(), null, null,
                new Vec3(origin.x(), origin.y(), origin.z()), POWER, false, Explosion.BlockInteraction.DESTROY);
        this.level.getRandom().setSeed(origin.seed());
        return Reflection.call(Reflection.method(ServerExplosion.class, "calculateExplodedPositions"), explosion);
    }

    private static List<BlockPos> platformPositions(BlockPos middle) {
        List<BlockPos> positions = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-PLATFORM_RADIUS, -1, -PLATFORM_RADIUS),
                middle.offset(PLATFORM_RADIUS, 0, PLATFORM_RADIUS))) {
            positions.add(pos.immutable());
        }
        return positions;
    }

    private void build(List<Block> materials) {
        for (BlockPos pos : platformPositions(this.platform)) {
            this.level.setBlockAndUpdate(pos, materialAt(pos, materials).defaultBlockState());
        }
    }

    private static Block materialAt(BlockPos pos, List<Block> materials) {
        return materials.get(Math.floorMod(pos.getX() + pos.getY() + pos.getZ(), materials.size()));
    }

    /** What is left of the platform. */
    private Map<BlockPos, BlockState> platformStates() {
        Map<BlockPos, BlockState> states = new HashMap<>();
        for (BlockPos pos : platformPositions(this.platform)) {
            BlockState state = this.level.getBlockState(pos);
            if (!state.isAir()) {
                states.put(pos, state);
            }
        }
        return states;
    }

    private void clear() {
        this.simulation().mobs().setGate(TurnGate.OPEN);
        this.blasts().setGate(BlastGate.OPEN);
        this.cow.discard();
        for (BlockPos pos : platformPositions(this.platform)) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        this.level.getEntitiesOfClass(ItemEntity.class, new AABB(this.platform).inflate(ITEM_SEARCH))
                .forEach(Entity::discard);
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }

    private BlastTurns blasts() {
        return this.simulation().blasts();
    }
}
