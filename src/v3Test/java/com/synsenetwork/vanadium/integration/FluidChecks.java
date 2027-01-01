package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.fluid.FlowGate;
import com.synsenetwork.vanadium.fluid.FluidProgress;
import com.synsenetwork.vanadium.fluid.FluidTurns;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.SavedTick;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Water and lava in stone channels across the border of two chunks at negative coordinates, far from all players.
 * While the turn of one flow is held on a worker, another channel fills, and a save has the held flow as a scheduled
 * tick. A stone that gets in its way meanwhile stays. Lava and water turn each other to stone, beside each other and
 * one above the other. Whoever copies or clears the scheduled ticks of an area gets a held flow, too. Last, the
 * chunks are unloaded while a flow is held, and it goes on once they are back.
 */
final class FluidChecks {
    private static final ChunkPos WEST = new ChunkPos(-320, -100);
    private static final ChunkPos EAST = new ChunkPos(WEST.x() + 1, WEST.z());

    /** In blocks from the lowest of the world, each in a section of its own and above the fixture's ground. */
    private static final int LOWER_HEIGHT = 18;
    private static final int UPPER_HEIGHT = 50;
    private static final int MIXED_HEIGHT = 82;

    /** In blocks within the chunks. The fourth block of each channel is in {@link #EAST}. */
    private static final int START = 13;
    private static final int ROW = 7;

    /** Water gets seven blocks far from its source, and the rest stays dry. */
    private static final int WET = 8;
    private static final int LENGTH = WET + 2;
    private static final int MIXED_LENGTH = 4;

    /** In blocks along x, from the lava at the start of the mixed channel. */
    private static final int SHAFT_AT = -6;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Captured terrain stays for fifteen seconds after it was last needed. */
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(90);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 180;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_fluid_checks", "release");

    /** Holds the first turn of one section that comes, and lets all others pass. */
    private static final class HeldFlow implements FlowGate {
        private final long section;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldFlow(BlockPos pos) {
            this.section = SectionPos.asLong(pos);
        }

        @Override
        public void solved(long solvedSection) {
            if (solvedSection != this.section || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held flow was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held flow was interrupted", e);
            }
        }
    }

    private final ServerLevel level;

    /** The sources of the two channels of water, which flow east. */
    private final BlockPos lower;
    private final BlockPos upper;

    /** Lava, with water at the other end of its channel. */
    private final BlockPos mixed;

    /** Water at the bottom of a shaft, with lava two blocks above it. */
    private final BlockPos shaft;

    /** All blocks that the checks change: first those with fluids, then the stone around them. */
    private final List<BlockPos> wet = new ArrayList<>();
    private final List<BlockPos> walls = new ArrayList<>();

    /** Of the current part. */
    private HeldFlow hold;
    private FluidProgress before = new FluidProgress(0, 0, 0, 0, 0);

    /** Whether {@link #WEST} was let go since it was last forced. */
    private boolean unloaded;

    FluidChecks(MinecraftServer server) {
        this.level = server.overworld();
        int minY = this.level.getMinY();
        this.lower = WEST.getBlockAt(START, minY + LOWER_HEIGHT, ROW);
        this.upper = WEST.getBlockAt(START, minY + UPPER_HEIGHT, ROW);
        this.mixed = WEST.getBlockAt(START, minY + MIXED_HEIGHT, ROW);
        this.shaft = this.mixed.east(SHAFT_AT);
        this.hold = new HeldFlow(this.upper);

        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.unloaded |= chunk.getLevel() == this.level && chunk.getPos().equals(WEST));
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        checks.then("fluids: load two chunks", () -> this.setForced(true));
        this.awaitTicking(checks);
        checks.then("fluids: build channels and a shaft", this::build);

        this.scheduleHeld(checks);
        this.scheduleStone(checks);
        this.scheduleLava(checks);
        this.scheduleArea(checks);
        this.scheduleUnload(checks);
        checks.then("fluids: clear the chunks and let them go", () -> {
            this.fluids().setGate(FlowGate.OPEN);
            this.clear(this.wet);
            this.clear(this.walls);
            this.setForced(false);
        });
    }

    private void scheduleHeld(TickedChecks checks) {
        this.holdUpper(checks, "fluids");
        checks.then("fluids: start another flow below", () -> {
            check(this.level.getBlockState(this.upper.east()).isAir(), "water flowed before its turn was done");
            this.place(this.lower, Blocks.WATER);
        });
        checks.await("fluids: it fills its channel across the border meanwhile", LIMIT,
                () -> this.isFull(this.lower));
        checks.then("fluids: the held flow has changed nothing and would be saved", () -> {
            this.checkHeld();
            check(this.level.getBlockState(this.upper.east()).isAir(), "the held flow changed a block");
            check(this.isSaved(this.upper), "the held flow would be lost in a crash");

            FluidProgress now = this.fluids().progress();
            // The last block of water has none of its own to give on.
            check(now.installedFromTurns() - this.before.installedFromTurns() >= WET - 1,
                    () -> "turns did not fill the channel: " + now);
        });
    }

    /** The held turn has seen air where the stone is, so its result must not count. */
    private void scheduleStone(TickedChecks checks) {
        checks.then("fluids: put a stone in the way of the held flow and release it", () -> {
            this.before = this.fluids().progress();
            this.place(this.upper.east(), Blocks.STONE);
            this.hold.released.countDown();
        });
        checks.await("fluids: its result is refused and no flow is left", LIMIT, () -> {
            check(this.level.getBlockState(this.upper.east()).is(Blocks.STONE), "water replaced a stone");
            return this.fluids().progress().refused() > this.before.refused() && !this.isSaved(this.upper);
        });
        checks.then("fluids: remove the stone", () -> this.place(this.upper.east(), Blocks.AIR));
        checks.await("fluids: the channel fills", LIMIT, () -> this.isFull(this.upper));
    }

    /** Which of the two gets further decides whether the lava itself or the lava that flowed turns to stone. */
    private void scheduleLava(TickedChecks checks) {
        checks.then("fluids: let lava and water meet", () -> {
            this.place(this.mixed.east(MIXED_LENGTH - 1), Blocks.WATER);
            this.place(this.mixed, Blocks.LAVA);
            this.place(this.shaft, Blocks.WATER);
            this.place(this.shaft.above(2), Blocks.LAVA);
        });
        checks.await("fluids: a stone is between them", LIMIT, () ->
                this.level.getBlockState(this.mixed).is(Blocks.OBSIDIAN)
                        || this.level.getBlockState(this.mixed.east()).is(Blocks.COBBLESTONE)
                        || this.level.getBlockState(this.mixed.east(2)).is(Blocks.COBBLESTONE));
        checks.await("fluids: lava that fell on water has made stone of it", LIMIT,
                () -> this.level.getBlockState(this.shaft).is(Blocks.STONE));
    }

    /** Vanilla's own commands only do this with the ticks of blocks, and mods also with those of fluids. */
    private void scheduleArea(TickedChecks checks) {
        this.emptyUpper(checks, "fluids, cleared");
        this.holdUpper(checks, "fluids, cleared");
        checks.then("fluids: copy and clear the ticks around the held flow", () -> {
            this.checkHeld();
            LevelTicks<Fluid> ticks = this.level.getFluidTicks();
            BlockPos copy = this.upper.above();
            ticks.copyArea(new BoundingBox(this.upper), new Vec3i(0, 1, 0));
            check(ticks.hasScheduledTick(copy, Fluids.WATER), "the copy lacks the held flow");
            check(this.isSaved(this.upper), "copying took the held flow away");

            ticks.clearArea(BoundingBox.fromCorners(this.upper, copy));
            check(!this.isSaved(copy), "the copy was not cleared");
            check(!this.isSaved(this.upper), "the held flow was not cleared");
        });
        checks.then("fluids: release the cleared turn", () -> {
            this.before = this.fluids().progress();
            this.hold.released.countDown();
        });
        checks.await("fluids: the cleared turn is done", LIMIT,
                () -> this.fluids().progress().solvedByTurns() > this.before.solvedByTurns());
        checks.then("fluids: no water has moved", () ->
                check(this.level.getBlockState(this.upper.east()).isAir(), "a cleared flow moved water"));
    }

    private void emptyUpper(TickedChecks checks, String part) {
        checks.then(part + ": empty the upper channel", () -> {
            for (int x = 0; x < LENGTH; x++) {
                this.level.setBlock(this.upper.east(x), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
        });
        checks.await(part + ": nothing flows in it any more", LIMIT, () -> !this.isSaved(this.upper));
    }

    private void scheduleUnload(TickedChecks checks) {
        this.emptyUpper(checks, "fluids, unloaded");
        this.holdUpper(checks, "fluids, unloaded");
        checks.then("fluids: let the chunks go with the held flow", () -> {
            this.checkHeld();
            this.unloaded = false;
            this.setForced(false);
        });
        checks.await("fluids: they are unloaded and Minecraft has the flow", UNLOAD_LIMIT, () -> this.unloaded
                && this.fluids().progress().handedBack() > this.before.handedBack());
        checks.then("fluids: load them again", () -> this.setForced(true));
        this.awaitTicking(checks);
        checks.await("fluids: the flow goes on without the held turn", LIMIT, () -> this.isFull(this.upper));

        checks.then("fluids: release the old turn", () -> {
            this.checkHeld();
            this.before = this.fluids().progress();
            this.hold.released.countDown();
        });
        checks.await("fluids: it is done", LIMIT,
                () -> this.fluids().progress().solvedByTurns() > this.before.solvedByTurns());
        checks.then("fluids: its result changed nothing", () ->
                check(this.isFull(this.upper), "a turn from before the unload changed the channel"));
    }

    /** Starts the upper flow, whose first turn is held then. */
    private void holdUpper(TickedChecks checks, String part) {
        checks.then(part + ": start a flow", () -> {
            this.before = this.fluids().progress();
            this.hold = new HeldFlow(this.upper);
            this.fluids().setGate(this.hold);
            this.place(this.upper, Blocks.WATER);
        });
        checks.await(part + ": a worker has solved and holds it", LIMIT, () -> this.hold.worker.get() != null);
        checks.then(part + ": that is a turn", this::checkHeld);
    }

    private void checkHeld() {
        Thread worker = this.hold.worker.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "the server");
        check(worker != Thread.currentThread(), "the server thread solved a flow");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                "the flow is not held any more");
    }

    private void awaitTicking(TickedChecks checks) {
        checks.await("fluids: the chunks tick", LIMIT, () ->
                this.level.isPositionTickingWithEntitiesLoaded(WEST.pack())
                        && this.level.isPositionTickingWithEntitiesLoaded(EAST.pack()));
    }

    private void build() {
        this.buildChannel(this.lower, LENGTH);
        this.buildChannel(this.upper, LENGTH);
        this.buildChannel(this.mixed, MIXED_LENGTH);

        this.buildChannel(this.shaft, 1);
        for (int y = 1; y <= 2; y++) {
            BlockPos inside = this.shaft.above(y);
            this.wet.add(inside);
            this.placeWall(inside.north());
            this.placeWall(inside.south());
            this.placeWall(inside.west());
            this.placeWall(inside.east());
        }
    }

    /** A trough of stone along x, one block wide and deep. */
    private void buildChannel(BlockPos first, int length) {
        for (int x = 0; x < length; x++) {
            BlockPos inside = first.east(x);
            this.wet.add(inside);
            this.placeWall(inside.below());
            this.placeWall(inside.north());
            this.placeWall(inside.south());
        }
        this.placeWall(first.west());
        this.placeWall(first.east(length));
    }

    private void placeWall(BlockPos pos) {
        this.place(pos, Blocks.STONE);
        this.walls.add(pos);
    }

    private void place(BlockPos pos, Block block) {
        check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), () -> "nothing was placed at " + pos);
    }

    private void clear(List<BlockPos> positions) {
        for (BlockPos pos : positions) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** Not setChunkForced, which waits for the chunk. */
    private void setForced(boolean forced) {
        this.level.getChunkSource().updateChunkForced(WEST, forced);
        this.level.getChunkSource().updateChunkForced(EAST, forced);
    }

    private FluidTurns fluids() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").fluids();
    }

    /** Whether the water has come as far as it gets, with vanilla's levels. */
    private boolean isFull(BlockPos source) {
        for (int x = 0; x < LENGTH; x++) {
            BlockState expected = x < WET
                    ? Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, x)
                    : Blocks.AIR.defaultBlockState();
            if (this.level.getBlockState(source.east(x)) != expected) {
                return false;
            }
        }
        return true;
    }

    /** Whether Minecraft would write a tick for the water there. */
    private boolean isSaved(BlockPos pos) {
        ChunkPos chunk = ChunkPos.containing(pos);
        for (SavedTick<Fluid> tick : this.level.getChunk(chunk.x(), chunk.z())
                .getTicksForSerialization(this.level.getGameTime()).fluids()) {
            if (tick.type() == Fluids.WATER && tick.pos().equals(pos)) {
                return true;
            }
        }
        return false;
    }
}
