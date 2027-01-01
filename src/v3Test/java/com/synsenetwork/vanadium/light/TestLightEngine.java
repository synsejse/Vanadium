package com.synsenetwork.vanadium.light;

import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Minecraft's engine with a list of tasks, as the threaded one has, and what the mixins add to that. Changes of empty
 * sections get to the list through Minecraft's own dispatcher, whose steps all run on the test's thread.
 */
final class TestLightEngine implements LightEngineAccess {
    /** What the engine works on for one kind of light. */
    private record Storage(DataLayerStorageMap<?> light, LongSet changedSections) {
        private static Storage of(LevelLightEngine engine, LightLayer layer) {
            Object storage = Reflection.get(Reflection.field(LightEngine.class, "storage"),
                    engine.getLayerListener(layer));
            return new Storage(
                    Reflection.get(Reflection.field(LayerLightSectionStorage.class, "updatingSectionData"), storage),
                    Reflection.get(Reflection.field(LayerLightSectionStorage.class, "changedSections"), storage));
        }
    }

    final VanillaLightWork work = new VanillaLightWork();

    /** What the next batch does first. */
    final List<Runnable> tasks = new ArrayList<>();

    /** Whether the dispatcher only moves in {@link #runDispatcherUntil} and {@link #runDispatcher}. */
    boolean holdsDispatcher;

    /** Blocks that were given back. */
    final List<Long> checked = new ArrayList<>();
    int scheduled;

    /** What the dispatcher and the light thread do next, one task at a time. */
    private final Queue<Runnable> steps = new ArrayDeque<>();
    private final ChunkTaskDispatcher dispatcher = new ChunkTaskDispatcher(
            new ConsecutiveExecutor(this.steps::add, "light"), this.steps::add);

    private final LevelLightEngine vanilla;
    private final Storage blockLight;
    private final @Nullable Storage skyLight;
    private @Nullable LightTurns turns;

    TestLightEngine(LightWorld world, boolean hasSky) {
        this.vanilla = light(world, hasSky);
        this.blockLight = Storage.of(this.vanilla, LightLayer.BLOCK);
        this.skyLight = hasSky ? Storage.of(this.vanilla, LightLayer.SKY) : null;
    }

    /** Lights the world from nothing. */
    static LevelLightEngine light(LightWorld world, boolean hasSky) {
        LevelLightEngine engine = new LevelLightEngine(world, true, hasSky);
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

    /** Of the light of blocks. */
    int level(BlockPos pos) {
        return this.level(LightLayer.BLOCK, pos);
    }

    int level(LightLayer layer, BlockPos pos) {
        return this.vanilla.getLayerListener(layer).getLightValue(pos);
    }

    void submitCheck(BlockPos pos) {
        this.work.submit(ChunkPos.pack(pos), () -> this.tasks.add(() -> this.vanilla.checkBlock(pos))).run();
    }

    void submitStatus(SectionPos section, boolean isEmpty) {
        long chunk = section.chunk().pack();
        this.dispatch(chunk, this.work.submit(chunk,
                () -> this.tasks.add(() -> this.vanilla.updateSectionStatus(section, isEmpty))));
    }

    private void dispatch(long chunk, Runnable task) {
        this.dispatcher.submit(task, chunk, () -> 0);
        if (!this.holdsDispatcher) {
            this.runDispatcher();
        }
    }

    void runDispatcher() {
        this.runDispatcherUntil(this.steps::isEmpty);
    }

    /** Stops right after the step that makes the condition true. */
    void runDispatcherUntil(BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            Runnable step = this.steps.poll();
            assertNotNull(step, "the dispatcher has nothing left to do");
            step.run();
        }
    }

    void runBatch() {
        LightTurns turns = this.turns;
        assertNotNull(turns);
        turns.settle();
        this.tasks.forEach(Runnable::run);
        this.tasks.clear();
        this.vanilla.runLightUpdates();
        this.work.complete(0);
        turns.finishSettled();
    }

    private Storage storage(LightLayer layer) {
        Storage storage = layer == LightLayer.BLOCK ? this.blockLight : this.skyLight;
        assertNotNull(storage, "the level has no light of the sky");
        return storage;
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
    public void vanadium$afterSectionChanges(long chunk, Runnable action) {
        this.dispatch(chunk, action);
    }

    @Override
    public void vanadium$checkBlock(long block) {
        this.checked.add(block);
        this.vanilla.checkBlock(BlockPos.of(block));
    }

    @Override
    public @Nullable DataLayer vanadium$light(LightLayer layer, long section) {
        return this.storage(layer).light().getLayer(section);
    }

    @Override
    public void vanadium$setLight(LightLayer layer, long section, DataLayer light) {
        Storage storage = this.storage(layer);
        storage.light().setLayer(section, light);
        storage.light().clearCache();
        storage.changedSections().add(section);
    }
}
