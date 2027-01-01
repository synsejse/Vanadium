package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.due.DueProgress;
import com.synsenetwork.vanadium.due.DueTicks;
import com.synsenetwork.vanadium.due.DueTurns;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Scheduled ticks whose order turns have made: a row of repeaters and some shafts with water, in a chunk at negative
 * coordinates that is loaded for them alone. They are built while the game is frozen, so the turns have all the time
 * they need, and each tick must run at its exact game time afterwards. Before that, queues of the checks' own do the
 * same as Minecraft's in every call, without a world.
 */
public final class ScheduledChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Far from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-9, -11);

    /** A row through the chunk, which is more than the server thread would put in order by itself. */
    private static final int REPEATERS = 16;
    private static final int REPEATER_DELAY = 2;
    private static final int REPEATER_ROW = 12;

    /** Shafts in a block of stone, one block apart. */
    private static final int SHAFTS_PER_SIDE = 4;
    private static final int SHAFTS = SHAFTS_PER_SIDE * SHAFTS_PER_SIDE;
    private static final int WATER_DELAY = 5;

    private static final int NO_LIMIT = 65_536;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final int groundY;

    private final List<BlockPos> repeaters = new ArrayList<>();

    /** The upper block of each shaft, which has the source. The water falls into the one below. */
    private final List<BlockPos> springs = new ArrayList<>();

    /** From before the building. */
    private DueProgress blocksBefore;
    private DueProgress fluidsBefore;

    /** The game time at which the repeaters and the water were scheduled. */
    private long scheduledAt;

    public ScheduledChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.blocksBefore = this.due().blocks();
        this.fluidsBefore = this.due().fluids();
        for (int x = 0; x < REPEATERS; x++) {
            this.repeaters.add(CHUNK.getBlockAt(x, this.groundY + 1, REPEATER_ROW));
        }
        for (int i = 0; i < SHAFTS; i++) {
            this.springs.add(CHUNK.getBlockAt(1 + 2 * (i % SHAFTS_PER_SIDE), this.groundY + 2,
                    1 + 2 * (i / SHAFTS_PER_SIDE)));
        }
    }

    public void schedule(TickedChecks checks) {
        checks.then("scheduled ticks: the queues do what Minecraft's do", ScheduledChecks::checkSameAsVanilla);
        checks.then("scheduled ticks: a chunk that goes takes its ticks along", ScheduledChecks::checkInterruptedTick);

        // Not setChunkForced, which waits for the chunk.
        checks.then("scheduled ticks: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("scheduled ticks: the chunk ticks", LIMIT,
                () -> this.level.isPositionTickingWithEntitiesLoaded(CHUNK.pack()));
        checks.then("scheduled ticks: build in a frozen game", () -> {
            this.server.tickRateManager().setFrozen(true);
            this.build();
        });
        checks.await("scheduled ticks: turns put them in order, and none runs", LIMIT, () -> {
            check(this.level.getGameTime() == this.scheduledAt, "the game time went on while the game was frozen");
            this.checkRepeaters(false);
            this.checkDryShafts();
            return this.due().blocks().orderedByTurns() - this.blocksBefore.orderedByTurns() >= REPEATERS
                    && this.due().fluids().orderedByTurns() - this.fluidsBefore.orderedByTurns() >= SHAFTS;
        });
        checks.then("scheduled ticks: a save has all, then let the game go on", () -> {
            this.checkSaved();
            this.server.tickRateManager().setFrozen(false);
        });

        checks.await("scheduled ticks: repeaters run and water starts on time", LIMIT, () -> {
            long passed = this.level.getGameTime() - this.scheduledAt;
            this.checkRepeaters(passed >= REPEATER_DELAY);
            if (passed < WATER_DELAY) {
                this.checkDryShafts();
                return false;
            }
            check(passed == WATER_DELAY, "missed the game time at which the water was due");
            check(this.due().fluids().admittedFromTurns() - this.fluidsBefore.admittedFromTurns() >= SHAFTS,
                    "the water did not start at its due game time");
            return true;
        });
        checks.then("scheduled ticks: they ran in the order that turns made", () -> {
            check(this.due().blocks().admittedFromTurns() - this.blocksBefore.admittedFromTurns() >= REPEATERS,
                    "the repeaters did not run in the order of a turn");
        });
        // The fluid ticks have started. Each section can finish at a different time.
        checks.await("scheduled ticks: the water reaches the foot of every shaft", LIMIT, () -> {
            for (BlockPos spring : this.springs) {
                if (!this.level.getFluidState(spring.below()).is(FluidTags.WATER)) {
                    return false;
                }
            }
            return true;
        });

        // Now the turns have to hurry. If they are late, the ticks must not be.
        checks.then("scheduled ticks: switch the repeaters off in a running game", () -> {
            this.setPower(Blocks.AIR.defaultBlockState());
            this.scheduledAt = this.level.getGameTime();
        });
        checks.await("scheduled ticks: the repeaters are on time again", LIMIT, () -> {
            long passed = this.level.getGameTime() - this.scheduledAt;
            this.checkRepeaters(passed < REPEATER_DELAY);
            return passed >= REPEATER_DELAY;
        });
        checks.then("scheduled ticks: clear the chunk and let it go", () -> {
            this.clear();
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    private DueTurns due() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").due();
    }

    private void build() {
        this.blocksBefore = this.due().blocks();
        this.fluidsBefore = this.due().fluids();
        this.scheduledAt = this.level.getGameTime();

        BlockState repeater = Blocks.REPEATER.defaultBlockState().setValue(RepeaterBlock.FACING, Direction.NORTH);
        for (BlockPos pos : this.repeaters) {
            this.place(pos.below(), Blocks.STONE.defaultBlockState());
            this.place(pos, repeater);
        }
        this.setPower(Blocks.REDSTONE_BLOCK.defaultBlockState());

        int side = 2 * SHAFTS_PER_SIDE;
        for (BlockPos pos : BlockPos.betweenClosed(CHUNK.getBlockAt(0, this.groundY, 0),
                CHUNK.getBlockAt(side, this.groundY + 2, side))) {
            this.place(pos, Blocks.STONE.defaultBlockState());
        }
        for (BlockPos spring : this.springs) {
            this.place(spring.below(), Blocks.AIR.defaultBlockState());
            this.place(spring, Blocks.WATER.defaultBlockState());
        }

        for (BlockPos pos : this.repeaters) {
            check(this.level.getBlockTicks().hasScheduledTick(pos, Blocks.REPEATER), "a repeater is not scheduled");
            check(!this.level.getBlockTicks().willTickThisTick(pos, Blocks.REPEATER), "a repeater ticks too early");
        }
        int scheduled = this.level.getBlockTicks().count();
        this.level.scheduleTick(this.repeaters.getFirst(), Blocks.REPEATER, 1);
        check(this.level.getBlockTicks().count() == scheduled, "a repeater was scheduled twice");
    }

    private void place(BlockPos pos, BlockState state) {
        check(this.level.setBlockAndUpdate(pos, state), () -> "nothing was placed at " + pos);
    }

    /** What the repeaters face, and so their input. */
    private void setPower(BlockState state) {
        for (BlockPos pos : this.repeaters) {
            this.place(pos.north(), state);
        }
    }

    private void checkRepeaters(boolean powered) {
        for (BlockPos pos : this.repeaters) {
            check(this.level.getBlockState(pos).getValue(RepeaterBlock.POWERED) == powered,
                    () -> "the repeater at " + pos + " is " + (powered ? "late" : "early") + " at game time "
                            + this.level.getGameTime() + ", scheduled at " + this.scheduledAt);
        }
    }

    private void checkDryShafts() {
        for (BlockPos spring : this.springs) {
            check(!this.level.getFluidState(spring.below()).is(FluidTags.WATER),
                    () -> "the water at " + spring + " is early at game time "
                            + this.level.getGameTime() + ", scheduled at " + this.scheduledAt);
        }
    }

    /** What Minecraft would write has nothing but its own fields, and every tick once with the delay that is left. */
    private void checkSaved() {
        ChunkAccess.PackedTicks saved = this.level.getChunk(CHUNK.x(), CHUNK.z())
                .getTicksForSerialization(this.level.getGameTime());
        for (BlockPos pos : this.repeaters) {
            checkSavedOnce(saved.blocks(), Blocks.REPEATER, pos, REPEATER_DELAY);
        }
        for (BlockPos spring : this.springs) {
            checkSavedOnce(saved.fluids(), Fluids.WATER, spring, WATER_DELAY);
        }
    }

    private static <T> void checkSavedOnce(List<SavedTick<T>> saved, T type, BlockPos pos, int delay) {
        int found = 0;
        for (SavedTick<T> tick : saved) {
            if (tick.type() == type && tick.pos().equals(pos)) {
                check(tick.delay() == delay, () -> "the tick at " + pos + " is saved with the delay " + tick.delay());
                found++;
            }
        }
        check(found == 1, "the tick at " + pos + " is saved " + found + " times");
    }

    /** The water turns into stone first, so that none runs out. */
    private void clear() {
        for (BlockPos spring : this.springs) {
            this.level.setBlockAndUpdate(spring, Blocks.STONE.defaultBlockState());
            this.level.setBlockAndUpdate(spring.below(), Blocks.STONE.defaultBlockState());
        }
        for (BlockPos pos : this.repeaters) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            this.level.setBlockAndUpdate(pos.below(), Blocks.AIR.defaultBlockState());
        }
        int side = 2 * SHAFTS_PER_SIDE;
        for (BlockPos pos : BlockPos.betweenClosed(CHUNK.getBlockAt(0, this.groundY, 0),
                CHUNK.getBlockAt(side, this.groundY + 2, side))) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** The same calls to Minecraft's queues and to ours, which have to give the same answers. */
    private static void checkSameAsVanilla() {
        List<String> expected = new QueueScript(new LevelTicks<>(_ -> true)).run();
        LevelTicks<Block> ticks = new LevelTicks<>(_ -> true);
        try (DueTicks<Block> due = attach(ticks)) {
            List<String> answers = new QueueScript(ticks).run();
            check(answers.equals(expected), () -> "Minecraft's queues say\n" + String.join("\n", expected)
                    + "\nand ours\n" + String.join("\n", answers));
            check(due.progress().admitted() > 0, "the mixin left the ticks to Minecraft's queues");
        }
    }

    private static <T> DueTicks<T> attach(LevelTicks<T> ticks) {
        return new DueTicks<>(ticks, Objects.requireNonNull(VanadiumServer.instance(), "the server").turns());
    }

    /** Uses what a level, a chunk or a command calls, on both sides of chunk borders at 0, and notes each answer. */
    private static final class QueueScript {
        private static final BlockPos WEST = new BlockPos(-1, 64, -1);
        private static final BlockPos EAST = new BlockPos(0, 64, 0);

        /** In a chunk without a container. */
        private static final BlockPos ABSENT = new BlockPos(80, 64, 80);

        private static final int COLUMN_TICKS = 20;

        private final LevelTicks<Block> ticks;
        private final LevelChunkTicks<Block> west = new LevelChunkTicks<>();
        private final List<String> answers = new ArrayList<>();
        private long now;
        private long nextOrder;

        QueueScript(LevelTicks<Block> ticks) {
            this.ticks = ticks;
        }

        List<String> run() {
            // One has ticks before the level knows it, as a chunk that was read from disk.
            this.west.schedule(new ScheduledTick<>(Blocks.OBSERVER, WEST.above(), 1, this.nextOrder++));
            this.ticks.addContainer(ChunkPos.containing(WEST), this.west);
            LevelChunkTicks<Block> east =
                    new LevelChunkTicks<>(List.of(new SavedTick<>(Blocks.LEVER, EAST, 1, TickPriority.NORMAL)));
            this.ticks.addContainer(ChunkPos.containing(EAST), east);
            this.noteState();
            east.unpack(this.now);
            // A chunk can come back with the container that it had.
            this.ticks.addContainer(ChunkPos.containing(WEST), this.west);

            this.schedule(Blocks.REPEATER, WEST, 2, TickPriority.NORMAL);
            this.schedule(Blocks.REPEATER, WEST, 1, TickPriority.EXTREMELY_HIGH);
            this.schedule(Blocks.COMPARATOR, WEST, 2, TickPriority.HIGH);
            TickPriority[] priorities = TickPriority.values();
            for (int i = 0; i < COLUMN_TICKS; i++) {
                this.schedule(Blocks.OBSERVER, EAST.above(i), 2 + i % 3, priorities[i % priorities.length]);
            }
            this.note("absent " + this.ticks.hasScheduledTick(ABSENT, Blocks.REPEATER));
            this.noteState();

            this.tick();
            this.ticks.clearArea(new BoundingBox(0, 67, 0, 0, 70, 0));
            this.ticks.copyArea(new BoundingBox(0, 75, 0, 0, 80, 0), new Vec3i(-1, 0, -1));
            // The copies have orders of their own, which no later tick may share: nothing would decide between them.
            this.nextOrder += NO_LIMIT;
            this.noteState();
            for (int i = 0; i < 4; i++) {
                this.tick();
            }

            this.ticks.removeContainer(ChunkPos.containing(WEST));
            this.noteState();
            this.tick();
            this.replaceEast(east);
            return this.answers;
        }

        /** A container that another one replaces keeps its ticks, and they run if it comes back. */
        private void replaceEast(LevelChunkTicks<Block> east) {
            this.schedule(Blocks.LEVER, EAST, 3, TickPriority.NORMAL);
            this.schedule(Blocks.LEVER, EAST.above(), NO_LIMIT, TickPriority.NORMAL);
            LevelChunkTicks<Block> replacement = new LevelChunkTicks<>();
            this.ticks.addContainer(ChunkPos.containing(EAST), replacement);
            this.note("replaced " + east.pack(this.now) + ", " + this.isPending(EAST, Blocks.LEVER));
            this.schedule(Blocks.LEVER, EAST, 1, TickPriority.NORMAL);
            this.tick();

            this.ticks.addContainer(ChunkPos.containing(EAST), east);
            this.note("back " + east.pack(this.now) + ", replacement " + replacement.pack(this.now));
            this.tick();
            this.tick();

            this.ticks.clearArea(BoundingBox.fromCorners(EAST, EAST.above()));
            this.schedule(Blocks.LEVER, EAST.above(), 1, TickPriority.NORMAL);
            this.tick();
            this.ticks.removeContainer(ChunkPos.containing(EAST));
            this.noteState();
        }

        private void schedule(Block block, BlockPos pos, int delay, TickPriority priority) {
            this.ticks.schedule(new ScheduledTick<>(block, pos, this.now + delay, priority, this.nextOrder++));
        }

        private void tick() {
            this.now++;
            this.ticks.tick(this.now, NO_LIMIT, this::runTick);
            this.noteState();
        }

        private void runTick(BlockPos pos, Block block) {
            this.note(this.now + " runs " + block + " at " + pos + ", again " + this.isPending(pos, block)
                    + ", repeater " + this.isPending(WEST, Blocks.REPEATER));
            if (block == Blocks.COMPARATOR && this.now < 4) {
                this.schedule(block, pos, 1, TickPriority.NORMAL);
                this.note("scheduled from its tick: " + this.isPending(pos, block));
            }
        }

        private String isPending(BlockPos pos, Block block) {
            return this.ticks.hasScheduledTick(pos, block) + "/" + this.ticks.willTickThisTick(pos, block);
        }

        private void noteState() {
            this.note(this.now + " has " + this.ticks.count() + ", repeater "
                    + this.isPending(WEST, Blocks.REPEATER) + ", west " + this.west.pack(this.now));
        }

        private void note(String answer) {
            this.answers.add(answer);
        }
    }

    /**
     * The level stops or a chunk goes in the middle of a tick, when Minecraft's queues would lose what is due. Here it
     * stays in what is saved.
     */
    private static void checkInterruptedTick() {
        BlockPos first = new BlockPos(-1, 64, 0);
        ChunkPos chunk = ChunkPos.containing(first);
        LevelTicks<Fluid> ticks = new LevelTicks<>(_ -> true);
        LevelChunkTicks<Fluid> container = new LevelChunkTicks<>();
        ticks.addContainer(chunk, container);
        List<BlockPos> ran = new ArrayList<>();

        DueTicks<Fluid> due = attach(ticks);
        try {
            scheduleThree(ticks, first);
            ticks.tick(1, NO_LIMIT, (pos, _) -> {
                ran.add(pos);
                check(container.pack(1).size() == 2, "a save during a tick has lost ticks that are due");
                due.close();
            });
            check(ran.equals(List.of(first)), "ticks ran on after the level was closed");
            check(container.pack(1).size() == 2 && ticks.hasScheduledTick(first.above(), Fluids.WATER),
                    "closing the level has lost ticks that were due");
        } finally {
            due.close();
        }
        ticks.tick(2, NO_LIMIT, (pos, _) -> ran.add(pos));
        check(ran.equals(List.of(first, first.above(), first.above(2))), () -> "Minecraft's queues got " + ran);

        ran.clear();
        try (DueTicks<Fluid> _ = attach(ticks)) {
            scheduleThree(ticks, first);
            ticks.tick(3, NO_LIMIT, (pos, _) -> {
                ran.add(pos);
                check(container.pack(3).size() == 2, "a chunk was saved without ticks that are due");
                ticks.removeContainer(chunk);
            });
            check(ran.equals(List.of(first)), "ticks ran in a chunk that is gone");
            check(ticks.count() == 0, "ticks are left of a chunk that is gone");
        }
    }

    private static void scheduleThree(LevelTicks<Fluid> ticks, BlockPos first) {
        for (int i = 0; i < 3; i++) {
            ticks.schedule(new ScheduledTick<>(Fluids.WATER, first.above(i), 1, i));
        }
    }
}
