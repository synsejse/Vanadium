package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.randomtick.DrawGate;
import com.synsenetwork.vanadium.randomtick.RandomTickProgress;
import com.synsenetwork.vanadium.randomtick.RandomTicks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A field of wheat in each of two chunks at negative coordinates, far from all players. While a worker is held that
 * draws the random ticks of one field, the other one grows. The held field grows once it is released. Nothing grows
 * while the game rule is 0. Last, the held field's chunk is unloaded, and it grows again once it is back.
 */
final class RandomTickChecks {
    private static final ChunkPos HELD_FIELD = new ChunkPos(-360, -210);
    private static final ChunkPos OTHER_FIELD = new ChunkPos(-340, -210);

    /** In blocks from the lowest of the world, above the fixture's ground. */
    private static final int FIELD_HEIGHT = 30;
    private static final int SIZE = 16;

    /** Of the game rule, for about one step of growth per game tick and field. */
    private static final int FAST = 300;

    /** Steps of growth that show that a field grows, of 7 for each of its plants. */
    private static final int GROWTH = 20;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** As in {@link FluidChecks}: the chunk can have other users for a while. */
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(90);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 300;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_random_tick_checks", "release");

    /** Holds the first draw for {@link #HELD_FIELD} that comes, and lets all others pass. */
    private static final class HeldDraw implements DrawGate {
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void drawn(int chunkX, int chunkZ) {
            if (chunkX != HELD_FIELD.x() || chunkZ != HELD_FIELD.z()
                    || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held draw was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held draw was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;

    /** The one that is installed or was the last. */
    private HeldDraw hold = new HeldDraw();

    /** The game rule's value before these checks. */
    private int speed;

    /** What the steps compare with. */
    private int heldGrowth;
    private int otherGrowth;
    private RandomTickProgress before = new RandomTickProgress(0, 0, 0, 0, 0);

    /** Whether {@link #HELD_FIELD} was let go since it was last forced. */
    private boolean unloaded;

    RandomTickChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();

        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.unloaded |= chunk.getLevel() == this.level && chunk.getPos().equals(HELD_FIELD));
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        checks.then("random ticks: load two chunks", () -> {
            this.setForced(HELD_FIELD, true);
            this.setForced(OTHER_FIELD, true);
        });
        checks.await("random ticks: the chunks tick", LIMIT, () ->
                this.isTicking(HELD_FIELD) && this.isTicking(OTHER_FIELD));

        this.scheduleHeld(checks);
        this.scheduleStop(checks);
        this.scheduleUnload(checks);
        checks.then("random ticks: remove the fields and let the chunks go", this::clear);
    }

    private void scheduleHeld(TickedChecks checks) {
        checks.then("random ticks: plant two fields and hold the draw for one", () -> {
            for (ChunkPos field : List.of(HELD_FIELD, OTHER_FIELD)) {
                this.plant(field);
                check(this.level.getRawBrightness(field.getBlockAt(0, this.cropY(), 0), 0) >= 9,
                        "the field is too dark to grow");
            }
            this.speed = this.level.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
            // Whatever was drawn for the speed before this, when the gate was open, doesn't count any more.
            this.holdNext();
            this.setSpeed(FAST);
        });
        checks.await("random ticks: a worker holds it", LIMIT, () -> this.hold.worker.get() != null);
        checks.then("random ticks: that is a turn", () -> {
            this.checkHeld();
            this.before = this.ticks().progress();
            this.heldGrowth = this.growth(HELD_FIELD);
            this.otherGrowth = this.growth(OTHER_FIELD);
        });
        // The second condition also shows that the held field had its game ticks, but went without them.
        checks.await("random ticks: the other field grows meanwhile", LIMIT, () ->
                this.growth(OTHER_FIELD) >= this.otherGrowth + GROWTH
                        && this.ticks().progress().missed() > this.before.missed());
        checks.then("random ticks: release the held field, which has not grown", () -> {
            this.checkHeld();
            check(this.growth(HELD_FIELD) == this.heldGrowth, "a field grew whose draw was held");
            this.hold.released.countDown();
        });
        checks.await("random ticks: it grows as well", LIMIT,
                () -> this.growth(HELD_FIELD) >= this.heldGrowth + GROWTH);
    }

    private void scheduleStop(TickedChecks checks) {
        checks.then("random ticks: set the game rule to 0", () -> this.setSpeed(0));
        checks.await("random ticks: no chunk has any left", LIMIT, () -> this.ticks().progress().columns() == 0);
        checks.then("random ticks: note how far the fields are", () -> {
            this.before = this.ticks().progress();
            this.heldGrowth = this.growth(HELD_FIELD);
            this.otherGrowth = this.growth(OTHER_FIELD);
        });
        // In a later tick, for which there was a draw before the rule changed.
        checks.then("random ticks: nothing was ticked or has grown", () -> {
            check(this.ticks().progress().ticked() == this.before.ticked(), "a block was ticked at a speed of 0");
            check(this.growth(HELD_FIELD) == this.heldGrowth && this.growth(OTHER_FIELD) == this.otherGrowth,
                    "a field grew at a speed of 0");
        });
    }

    private void scheduleUnload(TickedChecks checks) {
        checks.then("random ticks: hold the next draw", () -> {
            this.plant(HELD_FIELD);
            this.holdNext();
            this.setSpeed(FAST);
        });
        checks.await("random ticks: a worker holds that one", LIMIT, () -> this.hold.worker.get() != null);
        checks.then("random ticks: let its chunk go", () -> {
            this.checkHeld();
            this.unloaded = false;
            this.setForced(HELD_FIELD, false);
        });
        checks.await("random ticks: the chunk is unloaded, and its random ticks are forgotten", UNLOAD_LIMIT, () ->
                this.unloaded && !this.ticks().isTicked(HELD_FIELD));
        checks.then("random ticks: release the old draw and load the chunk again", () -> {
            this.checkHeld();
            check(this.level.getChunkSource().getChunkNow(HELD_FIELD.x(), HELD_FIELD.z()) == null,
                    "the held draw has loaded its chunk again");
            this.hold.released.countDown();
            this.setForced(HELD_FIELD, true);
        });
        checks.await("random ticks: it ticks again", LIMIT, () -> this.isTicking(HELD_FIELD));
        checks.then("random ticks: note how far it is", () -> this.heldGrowth = this.growth(HELD_FIELD));
        checks.await("random ticks: it grows on", LIMIT,
                () -> this.growth(HELD_FIELD) >= this.heldGrowth + GROWTH);
    }

    private void clear() {
        this.ticks().setGate(DrawGate.OPEN);
        this.setSpeed(this.speed);
        for (ChunkPos field : List.of(HELD_FIELD, OTHER_FIELD)) {
            this.fill(field, this.cropY(), Blocks.AIR.defaultBlockState());
            this.fill(field, this.cropY() - 1, Blocks.AIR.defaultBlockState());
            this.setForced(field, false);
        }
    }

    private void holdNext() {
        this.hold = new HeldDraw();
        this.ticks().setGate(this.hold);
    }

    private void checkHeld() {
        Thread worker = this.hold.worker.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "the server");
        check(worker != Thread.currentThread(), "the server thread drew random ticks");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                "the draw is not held any more");
    }

    private void plant(ChunkPos field) {
        this.fill(field, this.cropY() - 1, Blocks.FARMLAND.defaultBlockState());
        this.fill(field, this.cropY(), Blocks.WHEAT.defaultBlockState());
    }

    private void fill(ChunkPos field, int y, BlockState state) {
        for (BlockPos pos : blocksOf(field, y)) {
            this.level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        }
    }

    /** The ages of all plants together. */
    private int growth(ChunkPos field) {
        int growth = 0;
        for (BlockPos pos : blocksOf(field, this.cropY())) {
            BlockState state = this.level.getBlockState(pos);
            check(state.is(Blocks.WHEAT), () -> "the wheat is gone at " + pos.toShortString());
            growth += state.getValue(CropBlock.AGE);
        }
        return growth;
    }

    private static Iterable<BlockPos> blocksOf(ChunkPos field, int y) {
        return BlockPos.betweenClosed(field.getBlockAt(0, y, 0), field.getBlockAt(SIZE - 1, y, SIZE - 1));
    }

    private int cropY() {
        return this.level.getMinY() + FIELD_HEIGHT;
    }

    private void setSpeed(int speed) {
        this.level.getGameRules().set(GameRules.RANDOM_TICK_SPEED, speed, this.server);
    }

    /** Not setChunkForced, which waits for the chunk. */
    private void setForced(ChunkPos chunk, boolean forced) {
        this.level.getChunkSource().updateChunkForced(chunk, forced);
    }

    private boolean isTicking(ChunkPos chunk) {
        return this.level.isPositionEntityTicking(chunk.getBlockAt(0, this.cropY(), 0))
                && this.level.isPositionTickingWithEntitiesLoaded(chunk.pack());
    }

    private RandomTicks ticks() {
        return Objects.requireNonNull(RandomTicks.of(this.level), "Vanadium does not run random ticks");
    }
}
