package com.synsenetwork.vanadium.light;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jobs on real workers and Minecraft's own block light engine, in a {@link LightWorld}. The test's thread is both the
 * server's and the light thread, so each test decides what comes first. The mixins are for the live suite.
 */
@Timeout(60)
final class LightTurnsTest {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState LANTERN = Blocks.LANTERN.defaultBlockState();
    private static final BlockState SOUL_LANTERN = Blocks.SOUL_LANTERN.defaultBlockState();

    /** Where four chunks and two layers of sections meet. */
    private static final BlockPos CORNER = new BlockPos(0, -16, 0);

    /** So that all light of a changed block stays where the world has the sections around it. */
    private static final int MIN_BLOCK = -2;
    private static final int MAX_BLOCK = 17;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    /** One worker, so that a test can hold all of them. */
    private final TurnPool pool = new TurnPool(1, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final CountDownLatch released = new CountDownLatch(1);

    private final World world = new World();
    private final Engine engine = new Engine(this.world.blocks);
    private final LightTurns turns = new LightTurns(this.pool, new LightSolvers(LightWorld.MATERIALS, 1), this.engine,
            this.world, LightWorld.MIN_SECTION_Y - 1, LightWorld.MAX_SECTION_Y + 1);

    LightTurnsTest() {
        this.engine.vanadium$setLightTurns(this.turns);
    }

    @AfterEach
    void close() {
        this.released.countDown();
        this.turns.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    @Test
    void onlyWhatShinesDifferentlyIsTaken() {
        BlockState lamp = Blocks.REDSTONE_LAMP.defaultBlockState();
        assertTrue(this.turns.take(CORNER, AIR, LANTERN));
        assertTrue(this.turns.take(CORNER, LANTERN, SOUL_LANTERN));
        assertTrue(this.turns.take(CORNER, lamp, lamp.setValue(RedstoneLampBlock.LIT, true)));

        assertFalse(this.turns.take(CORNER, AIR, STONE));
        assertFalse(this.turns.take(CORNER, AIR, Blocks.GLOWSTONE.defaultBlockState()));
        assertFalse(this.turns.take(CORNER, AIR, Blocks.STONE_SLAB.defaultBlockState()));
        assertEquals(3, this.turns.progress().taken());
    }

    /** Minecraft's engine hears of neither change, and has the right light after both. */
    @Test
    void aLampLightsAllChunksAroundItAndLeavesNothing() {
        this.set(CORNER, LANTERN);
        this.settleAll();
        assertEquals(14, this.engine.level(CORNER.west()));
        assertEquals(13, this.engine.level(CORNER.west().north()));
        this.assertLightIsRight();

        this.set(CORNER, AIR);
        this.settleAll();
        assertEquals(0, this.engine.level(CORNER.west()));
        this.assertLightIsRight();

        assertEquals(2, this.turns.progress().installed());
        assertEquals(0, this.turns.progress().givenBack());
        assertTrue(this.turns.progress().solved() > 0);
    }

    @Test
    void allChangesBeforeAPumpAreOneJob() {
        this.set(CORNER, LANTERN);
        this.set(CORNER.west(2), LANTERN);
        this.set(CORNER, AIR);
        this.turns.pump();
        await(this.turns::hasEndedJobs, "the job was not solved");
        this.engine.runBatch();
        this.assertLightIsRight();
        assertEquals(3, this.turns.progress().taken());
        assertEquals(2, this.turns.progress().installed());
    }

    /** The stone stops some of the lantern's light. Without the give-back the job would light through it. */
    @Test
    void aJobThatMinecraftsEngineDisturbedIsGivenBack() {
        this.set(CORNER, LANTERN);
        this.turns.pump();
        await(this.turns::hasEndedJobs, "the job was not solved");
        this.set(CORNER.east(), STONE);
        this.engine.runBatch();

        assertEquals(List.of(CORNER.asLong()), this.engine.checked);
        assertEquals(1, this.turns.progress().givenBack());
        assertEquals(0, this.turns.progress().installed());
        this.assertLightIsRight();
    }

    @Test
    void nothingIsSolvedWhileMinecraftsEngineIsBusyThere() {
        this.set(CORNER.east(), STONE);
        this.set(CORNER, LANTERN);
        this.turns.pump();
        this.engine.runBatch();
        assertEquals(1, this.turns.progress().givenBack());
        assertEquals(0, this.turns.progress().solved());
        this.assertLightIsRight();
    }

    @Test
    void tasksFarAwayDisturbNoJob() {
        this.set(CORNER, LANTERN);
        this.turns.pump();
        this.engine.work.submit(ChunkPos.pack(3, 0), () -> this.engine.tasks.add(new BlockPos(48, 0, 0).asLong()))
                .run();
        await(this.turns::hasEndedJobs, "the job was not solved");
        this.engine.runBatch();
        assertEquals(1, this.turns.progress().installed());
    }

    @Test
    void withoutANeighbourMinecraftLightsIt() {
        this.world.missing = new ChunkPos(2, -1);
        this.set(CORNER, LANTERN);
        this.turns.pump();
        this.engine.runBatch();
        assertEquals(1, this.turns.progress().givenBack());
        this.assertLightIsRight();
    }

    /** The first job counts for the world as it was then, and the lamp that has gone since waits for it. */
    @Test
    void aChangeNearAJobWaitsForIt() {
        this.holdWorker();
        this.set(CORNER, LANTERN);
        this.turns.pump();
        this.set(CORNER, AIR);
        this.set(CORNER.above(3), SOUL_LANTERN);
        this.turns.pump();
        assertFalse(this.turns.hasEndedJobs());

        this.released.countDown();
        await(this.turns::hasEndedJobs, "the first job was not solved");
        this.engine.runBatch();
        assertEquals(15, this.engine.level(CORNER));
        assertEquals(1, this.turns.progress().installed());

        this.settleAll();
        this.assertLightIsRight();
        assertEquals(3, this.turns.progress().installed());
        assertEquals(List.of(), this.engine.checked);
    }

    @Test
    void anUnloadComesAfterTheLightNearIt() {
        this.holdWorker();
        this.set(CORNER, LANTERN);
        this.turns.pump();
        this.set(CORNER.east(), SOUL_LANTERN);
        assertNull(this.turns.beforeUnload(ChunkPos.pack(3, 0)));
        assertEquals(0, this.turns.progress().givenBack());

        CompletableFuture<?> unfinished = this.turns.beforeUnload(ChunkPos.pack(-2, 1));
        assertNotNull(unfinished);
        assertEquals(1, this.engine.scheduled);
        this.engine.runBatch();
        assertFalse(unfinished.isDone());

        this.released.countDown();
        this.settleAll();
        assertTrue(unfinished.isDone());
        assertNull(this.turns.beforeUnload(ChunkPos.pack(-2, 1)));
        // The job began before the engine lit the other block, so its light no longer fits.
        assertEquals(2, this.turns.progress().givenBack());
        this.assertLightIsRight();
    }

    @Test
    void closingGivesEverythingBackWithoutWaiting() {
        this.holdWorker();
        this.set(CORNER, LANTERN);
        this.turns.pump();
        this.set(CORNER.east(), SOUL_LANTERN);
        this.turns.close();
        assertFalse(this.turns.take(CORNER, LANTERN, AIR));

        this.engine.runBatch();
        this.turns.pump();
        assertTrue(this.turns.isIdle());
        assertEquals(2, this.turns.progress().givenBack());
        this.assertLightIsRight();
    }

    /** Any order of changes, pumps and batches ends with the light that Minecraft gives the same world at once. */
    @Test
    void bothEnginesTogetherAreRight() {
        BlockState[] states = {
                AIR, AIR, LANTERN, LANTERN, SOUL_LANTERN, Blocks.TORCH.defaultBlockState(), STONE,
                Blocks.GLOWSTONE.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState()
        };
        Random random = new Random(11);
        for (int round = 0; round < 40; round++) {
            // Opaque blocks in every other round only, or hardly a job would end undisturbed.
            int choices = round % 2 == 0 ? 6 : states.length;
            for (int i = 0; i < 25; i++) {
                BlockPos pos = new BlockPos(random.nextInt(MIN_BLOCK, MAX_BLOCK + 1), random.nextInt(-22, -10),
                        random.nextInt(MIN_BLOCK, MAX_BLOCK + 1));
                this.set(pos, states[random.nextInt(choices)]);
                if (random.nextInt(4) == 0) {
                    this.turns.pump();
                }
                if (random.nextInt(4) == 0) {
                    this.engine.runBatch();
                }
            }
            this.settleAll();
            this.assertLightIsRight();
        }
        assertTrue(this.turns.progress().installed() > 0);
        assertTrue(this.turns.progress().givenBack() > 0);
    }

    /** As a chunk does it. */
    private void set(BlockPos pos, BlockState state) {
        BlockState before = this.world.state(pos);
        if (before == state) {
            return;
        }
        this.world.blocks.set(pos.getX(), pos.getY(), pos.getZ(), state);
        if (LightEngine.hasDifferentLightProperties(before, state) && !this.turns.take(pos, before, state)) {
            this.engine.submitCheck(pos);
        }
    }

    private void holdWorker() {
        CountDownLatch entered = new CountDownLatch(1);
        TurnHandle holder = this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> {
            entered.countDown();
            await(this.released, "the worker was not released");
        });
        assertNotNull(holder);
        holder.signal();
        await(entered, "the worker was not held");
    }

    private void settleAll() {
        await(() -> {
            this.turns.pump();
            this.engine.runBatch();
            return this.turns.isIdle();
        }, "the light was not settled");
    }

    /** In every section that has all its neighbours. */
    private void assertLightIsRight() {
        LevelLightEngine expected = Engine.light(this.world.blocks);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int lastY = LightWorld.MIN_Y + LightWorld.HEIGHT + SectionPos.SECTION_MASK;
        for (int y = LightWorld.MIN_Y - SectionPos.SECTION_SIZE; y <= lastY; y++) {
            for (int z = LightWorld.MIN_BLOCK; z <= LightWorld.MAX_BLOCK; z++) {
                for (int x = LightWorld.MIN_BLOCK; x <= LightWorld.MAX_BLOCK; x++) {
                    pos.set(x, y, z);
                    assertEquals(expected.getLayerListener(LightLayer.BLOCK).getLightValue(pos),
                            this.engine.level(pos), pos::toShortString);
                }
            }
        }
    }

    /** Lets a test take a chunk away. */
    private static final class World implements LightInputs {
        private final LightWorld blocks = new LightWorld();
        private @Nullable ChunkPos missing;

        private World() {
            this.blocks.fill(LightWorld.MIN_BLOCK, -20, LightWorld.MIN_BLOCK, LightWorld.MAX_BLOCK, -20,
                    LightWorld.MAX_BLOCK, STONE);
        }

        private BlockState state(BlockPos pos) {
            return this.blocks.getChunkForLighting(SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ())).getBlockState(pos);
        }

        /** The blocks that change here have all sections that matter, also at the edge of the small world. */
        @Override
        public boolean areLit(LongSet chunks) {
            return this.missing == null || !chunks.contains(this.missing.pack());
        }

        /** All are, so that one pump begins with every job, however slow the machine is. */
        @Override
        public LightSection known(int sectionX, int sectionY, int sectionZ) {
            LightSection section = this.blocks.section(sectionX, sectionY, sectionZ);
            assertNotNull(section, () -> "the world is too small for " + sectionX + " " + sectionY + " " + sectionZ);
            return section;
        }

        @Override
        public LightSection copy(int sectionX, int sectionY, int sectionZ) {
            throw new AssertionError("every section is known");
        }
    }

    /** Minecraft's engine with a list of tasks, as the threaded one has, and what the mixins add to that. */
    private static final class Engine implements LightEngineAccess {
        private final LevelLightEngine vanilla;
        private final VanillaLightWork work = new VanillaLightWork();

        private final DataLayerStorageMap<?> light;
        private final LongSet changedSections;

        /** Blocks that the next batch checks. */
        private final List<Long> tasks = new ArrayList<>();

        /** Blocks that were given back. */
        private final List<Long> checked = new ArrayList<>();
        private int scheduled;
        private @Nullable LightTurns turns;

        private Engine(LightWorld world) {
            this.vanilla = light(world);
            Object storage = Reflection.get(Reflection.field(LightEngine.class, "storage"),
                    this.vanilla.getLayerListener(LightLayer.BLOCK));
            this.light = Reflection.get(Reflection.field(LayerLightSectionStorage.class, "updatingSectionData"),
                    storage);
            this.changedSections = Reflection.get(Reflection.field(LayerLightSectionStorage.class, "changedSections"),
                    storage);
        }

        /** Lights the world from nothing. */
        private static LevelLightEngine light(LightWorld world) {
            LevelLightEngine engine = new LevelLightEngine(world, true, false);
            List<ChunkPos> chunks = ChunkPos.rangeClosed(ChunkPos.ZERO, 2).toList();
            for (ChunkPos chunk : chunks) {
                for (int y = LightWorld.MIN_SECTION_Y; y <= LightWorld.MAX_SECTION_Y; y++) {
                    engine.updateSectionStatus(SectionPos.of(chunk, y), false);
                }
            }
            chunks.forEach(engine::propagateLightSources);
            engine.runLightUpdates();
            return engine;
        }

        private int level(BlockPos pos) {
            return this.vanilla.getLayerListener(LightLayer.BLOCK).getLightValue(pos);
        }

        private void submitCheck(BlockPos pos) {
            this.work.submit(ChunkPos.pack(pos), () -> this.tasks.add(pos.asLong())).run();
        }

        private void runBatch() {
            LightTurns turns = this.turns;
            assertNotNull(turns);
            turns.settle();
            for (long block : this.tasks) {
                this.vanilla.checkBlock(BlockPos.of(block));
            }
            this.tasks.clear();
            this.vanilla.runLightUpdates();
            this.work.complete(0);
            turns.finishSettled();
        }

        @Override
        public VanillaLightWork vanadium$work() {
            return this.work;
        }

        @Override
        public @Nullable LightTurns vanadium$lightTurns() {
            return this.turns;
        }

        @Override
        public void vanadium$setLightTurns(LightTurns turns) {
            this.turns = turns;
        }

        @Override
        public void vanadium$scheduleUpdate() {
            this.scheduled++;
        }

        @Override
        public void vanadium$checkBlock(long block) {
            this.checked.add(block);
            this.vanilla.checkBlock(BlockPos.of(block));
        }

        @Override
        public @Nullable DataLayer vanadium$blockLight(long section) {
            return this.light.getLayer(section);
        }

        @Override
        public void vanadium$setBlockLight(long section, DataLayer light) {
            this.light.setLayer(section, light);
            this.light.clearCache();
            this.changedSections.add(section);
        }
    }
}
