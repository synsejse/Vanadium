package com.synsenetwork.vanadium.light;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
 * As {@link LightTurnsTest}, with a sky above a roof over the whole world and walls that stop light. Each test compares
 * both kinds of light to what Minecraft's engines make of the same blocks from nothing.
 */
@Timeout(60)
final class SkyLightTurnsTest {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState LANTERN = Blocks.LANTERN.defaultBlockState();

    private static final int ROOF = -3;

    /** In the roof, where four chunks meet. The room below it reaches through two sections. */
    private static final BlockPos HOLE = new BlockPos(0, ROOF, 0);

    /** On the floor under the hole. */
    private static final BlockPos GROUND = new BlockPos(0, TestLightInputs.FLOOR + 1, 0);

    /** At the top of the highest section, which is empty but for it after {@link #emptyTopSections}. */
    private static final BlockPos TOP = new BlockPos(0, SectionPos.SECTION_MASK, 0);

    /** So that all light of a changed block stays where the world has the sections around it. */
    private static final int MIN_BLOCK = -2;
    private static final int MAX_BLOCK = 17;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    /** One worker, so that a test can hold all of them. */
    private final TurnPool pool = new TurnPool(1, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final CountDownLatch released = new CountDownLatch(1);

    private final TestLightInputs world = new TestLightInputs(true);
    private final TestLightEngine engine;
    private final LightTurns turns;

    SkyLightTurnsTest() {
        this.world.fillLayer(ROOF, STONE);
        this.engine = new TestLightEngine(this.world.blocks, true);
        this.turns = new LightTurns(this.pool, new LightSolvers(LightWorld.MATERIALS, 1), this.engine, this.world,
                LightWorld.MIN_SECTION_Y - 1, LightWorld.MAX_SECTION_Y + 1);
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
    void aHoleInTheRoofLightsAllChunksAroundItUntilItIsClosed() {
        this.set(HOLE, AIR);
        this.settleAll();
        assertEquals(15, this.sky(GROUND));
        assertEquals(14, this.sky(GROUND.west()));
        assertEquals(13, this.sky(GROUND.west().north()));
        this.assertLightIsRight();

        this.set(HOLE, STONE);
        this.settleAll();
        assertEquals(0, this.sky(GROUND));
        assertEquals(0, this.sky(GROUND.west()));
        this.assertLightIsRight();
        this.assertSolvedByTurns(2);
    }

    /** The sky's lowest source moves up to the lid and down again, and with it the light of all the shaft below. */
    @Test
    void aLidInTheShaftMovesWhereTheSkyEnds() {
        this.set(HOLE, AIR);
        this.settleAll();
        BlockPos lid = HOLE.below(8);
        this.set(lid, STONE);
        this.settleAll();
        assertEquals(15, this.sky(lid.above()));
        assertEquals(11, this.sky(lid.below()));
        this.assertLightIsRight();

        this.set(lid, AIR);
        this.settleAll();
        assertEquals(15, this.sky(GROUND));
        this.assertLightIsRight();
        this.assertSolvedByTurns(3);
    }

    /** Between two batches the engine has neither of them, and after the next one both. */
    @Test
    void theLightOfBlocksAndOfTheSkyComesAtOnce() {
        this.set(GROUND.west(), LANTERN);
        this.set(HOLE, AIR);
        this.turns.pump();
        await(this.turns::hasEndedJobs, "the job was not solved");
        assertEquals(0, this.sky(GROUND));
        assertEquals(0, this.engine.level(GROUND));

        this.engine.runBatch();
        assertEquals(15, this.sky(GROUND));
        assertEquals(14, this.engine.level(GROUND));
        this.assertLightIsRight();
        this.assertSolvedByTurns(2);
    }

    /** The job knows the roof with the hole. What has changed since is solved after it and not undone by it. */
    @Test
    void aRoofThatIsClosedWhileItsHoleIsSolvedEndsDark() {
        this.holdWorker();
        this.set(HOLE, AIR);
        this.turns.pump();
        this.set(HOLE, STONE);
        this.turns.pump();
        assertFalse(this.turns.hasEndedJobs());

        this.released.countDown();
        await(this.turns::hasEndedJobs, "the first job was not solved");
        this.engine.runBatch();
        assertEquals(15, this.sky(GROUND));

        this.settleAll();
        assertEquals(0, this.sky(GROUND));
        this.assertLightIsRight();
        this.assertSolvedByTurns(2);
    }

    /** Minecraft's engine gets the hole of the held job. The second job begins after that, and the first stays out. */
    @Test
    void aHeldJobThatIsOutOfDateIsNeverInstalled() {
        this.holdWorker();
        this.set(HOLE, AIR);
        this.turns.pump();
        this.engine.submitCheck(GROUND.east(5));
        this.engine.runBatch();
        this.turns.pump();
        this.engine.runBatch();
        assertEquals(List.of(HOLE.asLong()), this.engine.checked);
        assertEquals(15, this.sky(GROUND));
        this.assertLightIsRight();

        this.set(HOLE, STONE);
        this.turns.pump();
        assertFalse(this.turns.isIdle());
        this.released.countDown();
        this.settleAll();
        assertEquals(1, this.turns.progress().installed());
        assertEquals(1, this.turns.progress().givenBack());
        this.assertLightIsRight();
    }

    @Test
    void anUnloadComesAfterTheSkyLightNearIt() {
        this.holdWorker();
        this.set(HOLE, AIR);
        this.turns.pump();
        CompletableFuture<?> unfinished = this.turns.beforeUnload(ChunkPos.pack(-2, 1));
        assertNotNull(unfinished);
        this.engine.runBatch();
        assertFalse(unfinished.isDone());

        this.released.countDown();
        this.settleAll();
        assertTrue(unfinished.isDone());
        this.assertLightIsRight();
        this.assertSolvedByTurns(1);
    }

    @Test
    void anUnloadGivesBackWhatNobodyHasBegunWith() {
        this.set(HOLE, AIR);
        CompletableFuture<?> unfinished = this.turns.beforeUnload(ChunkPos.pack(1, -2));
        assertNotNull(unfinished);
        this.engine.runBatch();
        assertTrue(unfinished.isDone());
        assertEquals(0, this.turns.progress().solved());
        this.assertLightIsRight();
    }

    /**
     * A block in an empty section makes Minecraft store light around it, also above. Until the engine has been told, a
     * check of the block would find nowhere to put its light.
     */
    @Test
    void aBlockInAnEmptySectionIsCheckedOnceMinecraftStoresItsLight() {
        this.emptyTopSections();
        this.engine.submitStatus(SectionPos.of(TOP), false);
        this.set(TOP, LANTERN);
        this.turns.pump();
        this.engine.runBatch();
        this.turns.pump();
        this.engine.runBatch();
        assertEquals(List.of(), this.engine.checked);

        this.engine.runDispatcher();
        this.engine.runBatch();
        assertEquals(List.of(TOP.asLong()), this.engine.checked);
        assertEquals(14, this.engine.level(TOP.above()));
        this.assertLightIsRight();
    }

    /**
     * Minecraft hands on the tasks of one chunk at a time. So the engine gets a later task of the other chunk before
     * the earlier one of the lantern's, and has as many tasks for both as there were when the job was given back.
     */
    @Test
    void aLaterTaskOfAnotherChunkDoesNotStandInForAnEarlierOne() {
        this.emptyTopSections();
        BlockPos other = GROUND.east(SectionPos.SECTION_SIZE);
        this.engine.submitStatus(SectionPos.of(other), false);
        this.engine.submitStatus(SectionPos.of(TOP), false);
        this.set(TOP, LANTERN);
        this.set(other, LANTERN);
        this.turns.pump();
        this.engine.runBatch();

        this.engine.submitStatus(SectionPos.of(other), false);
        this.engine.runDispatcherUntil(() -> this.engine.tasks.size() == 2);
        this.engine.runBatch();
        assertEquals(List.of(), this.engine.checked);

        this.engine.runDispatcher();
        this.engine.runBatch();
        assertEquals(2, this.engine.checked.size());
        assertEquals(14, this.engine.level(TOP.above()));
        this.assertLightIsRight();
    }

    /** Or a chunk that changes all the time would never get its light. */
    @Test
    void laterTasksOfTheSameChunkDoNotDelayACheck() {
        this.emptyTopSections();
        this.engine.submitStatus(SectionPos.of(TOP), false);
        this.set(TOP, LANTERN);
        this.turns.pump();
        this.engine.runBatch();

        this.engine.submitStatus(SectionPos.of(TOP), false);
        this.engine.runDispatcherUntil(this.turns::hasEndedJobs);
        assertEquals(1, this.engine.tasks.size(), "the later task is in the list as well");
        this.engine.runBatch();
        assertEquals(List.of(TOP.asLong()), this.engine.checked);
        assertEquals(14, this.engine.level(TOP.above()));
        this.assertLightIsRight();
    }

    /** The level closes while the engine hasn't been told of the section. The unload waits for it, and nothing else. */
    @Test
    void aCheckThatWaitsWhenTheLevelClosesComesBeforeTheUnload() {
        this.emptyTopSections();
        this.engine.submitStatus(SectionPos.of(TOP), false);
        this.set(TOP, LANTERN);
        this.turns.close();
        CompletableFuture<?> unfinished = this.turns.beforeUnload(ChunkPos.pack(TOP));
        assertNotNull(unfinished);
        this.engine.runBatch();
        assertFalse(unfinished.isDone());
        assertFalse(this.turns.hasEndedJobs(), "the light thread would be woken for nothing");

        this.engine.runDispatcher();
        assertTrue(this.turns.hasEndedJobs());
        this.engine.runBatch();
        assertTrue(unfinished.isDone());
        this.turns.pump();
        assertTrue(this.turns.isIdle());
        assertEquals(14, this.engine.level(TOP.above()));
        this.assertLightIsRight();
    }

    @Test
    void tooManyChangesAtOnceAreMinecrafts() {
        int changes = 0;
        for (int y = TestLightInputs.FLOOR + 1; y <= TestLightInputs.FLOOR + 3; y++) {
            for (int z = MIN_BLOCK; z <= MAX_BLOCK; z++) {
                for (int x = MIN_BLOCK; x <= MAX_BLOCK; x++) {
                    this.set(new BlockPos(x, y, z), STONE);
                    changes++;
                }
            }
        }
        this.set(HOLE, AIR);
        this.settleAll();
        assertEquals(changes + 1, this.turns.progress().givenBack());
        assertEquals(0, this.turns.progress().solved());
        this.assertLightIsRight();
    }

    /** Any order of changes, pumps and batches, also with some that only Minecraft's engine hears of. */
    @Test
    void bothEnginesTogetherAreRight() {
        BlockState[] states = {
                AIR, AIR, AIR, STONE, STONE, LANTERN, Blocks.GLOWSTONE.defaultBlockState(),
                Blocks.GLASS.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.STONE_SLAB.defaultBlockState()
        };
        Random random = new Random(23);
        for (int round = 0; round < 40; round++) {
            for (int i = 0; i < 25; i++) {
                // Every third change is in the roof.
                int y = i % 3 == 0 ? ROOF : random.nextInt(TestLightInputs.FLOOR - 2, ROOF + 3);
                BlockPos pos = new BlockPos(random.nextInt(MIN_BLOCK, MAX_BLOCK + 1), y,
                        random.nextInt(MIN_BLOCK, MAX_BLOCK + 1));
                BlockState state = states[random.nextInt(states.length)];
                // In every other round only, or hardly a job would end undisturbed.
                if (round % 2 == 1 && random.nextInt(8) == 0) {
                    this.world.blocks.set(pos.getX(), pos.getY(), pos.getZ(), state);
                    this.engine.submitCheck(pos);
                } else {
                    this.set(pos, state);
                }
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

    /** Tells the engine so, and holds its dispatcher from then on. */
    private void emptyTopSections() {
        ChunkPos.rangeClosed(ChunkPos.ZERO, 2).forEach(chunk ->
                this.engine.submitStatus(SectionPos.of(chunk, LightWorld.MAX_SECTION_Y), true));
        this.engine.runBatch();
        this.engine.holdsDispatcher = true;
    }

    /** As a chunk does it. */
    private void set(BlockPos pos, BlockState state) {
        BlockState before = this.world.state(pos);
        if (before == state) {
            return;
        }

        int lowestBefore = this.world.blocks.lowestSourceY(pos.getX(), pos.getZ());
        this.world.blocks.set(pos.getX(), pos.getY(), pos.getZ(), state);
        if (LightEngine.hasDifferentLightProperties(before, state)) {
            this.turns.noteSky(pos, lowestBefore, this.world.blocks.lowestSourceY(pos.getX(), pos.getZ()));
            assertTrue(this.turns.take(pos, before, state));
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

    private int sky(BlockPos pos) {
        return this.engine.level(LightLayer.SKY, pos);
    }

    private void assertSolvedByTurns(int changes) {
        LightProgress progress = this.turns.progress();
        assertEquals(changes, progress.installed());
        assertEquals(0, progress.givenBack());
        assertTrue(progress.solvedSky() > 0);
        assertTrue(progress.solved() > progress.solvedSky());
        assertEquals(List.of(), this.engine.checked);
    }

    /** Both kinds of light, in the whole world and a section above and below it. */
    private void assertLightIsRight() {
        LevelLightEngine expected = TestLightEngine.light(this.world.blocks, true);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int lastY = LightWorld.MIN_Y + LightWorld.HEIGHT + SectionPos.SECTION_MASK;
        for (LightLayer layer : LightLayer.values()) {
            for (int y = LightWorld.MIN_Y - SectionPos.SECTION_SIZE; y <= lastY; y++) {
                for (int z = LightWorld.MIN_BLOCK; z <= LightWorld.MAX_BLOCK; z++) {
                    for (int x = LightWorld.MIN_BLOCK; x <= LightWorld.MAX_BLOCK; x++) {
                        pos.set(x, y, z);
                        assertEquals(expected.getLayerListener(layer).getLightValue(pos),
                                this.engine.level(layer, pos), () -> layer + " at " + pos.toShortString());
                    }
                }
            }
        }
    }
}
