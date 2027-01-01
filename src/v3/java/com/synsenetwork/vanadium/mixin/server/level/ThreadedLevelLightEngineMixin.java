package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.synsenetwork.vanadium.light.LightEngineAccess;
import com.synsenetwork.vanadium.light.LightStorageAccess;
import com.synsenetwork.vanadium.light.LightTurns;
import com.synsenetwork.vanadium.light.VanillaLightWork;
import com.synsenetwork.vanadium.mixin.world.level.lighting.LightEngineAccessor;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.IntSupplier;

/**
 * Counts the engine's tasks, and lets {@link LightTurns} settle its jobs between two batches, when nothing is left in
 * the engine's queues. The light thread is whichever one runs the engine's consecutive executor.
 */
@Mixin(ThreadedLevelLightEngine.class)
public abstract class ThreadedLevelLightEngineMixin extends LevelLightEngine implements LightEngineAccess {
    @Shadow
    @Final
    private ObjectList<?> lightTasks;

    @Shadow
    @Final
    private ChunkTaskDispatcher taskDispatcher;

    @Unique
    private VanillaLightWork vanadium$work;

    /** Set by the server thread, read by the light thread. */
    @Unique
    private volatile @Nullable LightTurns vanadium$lightTurns;

    protected ThreadedLevelLightEngineMixin(LightChunkGetter chunkSource, boolean hasBlockLight, boolean hasSkyLight) {
        super(chunkSource, hasBlockLight, hasSkyLight);
    }

    @Shadow
    public abstract void tryScheduleUpdate();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createWork(CallbackInfo ci) {
        this.vanadium$work = new VanillaLightWork();
    }

    @Override
    public VanillaLightWork vanadium$work() {
        return this.vanadium$work;
    }

    @Override
    public @Nullable LightTurns vanadium$lightTurns() {
        return this.vanadium$lightTurns;
    }

    @Override
    public void vanadium$setLightTurns(LightTurns turns) {
        this.vanadium$lightTurns = turns;
    }

    @Override
    public void vanadium$scheduleUpdate() {
        this.tryScheduleUpdate();
    }

    /** Every task of the engine goes through here. */
    @ModifyArg(method = "addTask(IILjava/util/function/IntSupplier;"
            + "Lnet/minecraft/server/level/ThreadedLevelLightEngine$TaskType;Ljava/lang/Runnable;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkTaskDispatcher;"
                    + "submit(Ljava/lang/Runnable;JLjava/util/function/IntSupplier;)V"), index = 0)
    private Runnable vanadium$countTask(Runnable list, long chunk, IntSupplier level) {
        return this.vanadium$work.submit(chunk, list);
    }

    @Inject(method = "tryScheduleUpdate", at = @At("HEAD"))
    private void vanadium$pump(CallbackInfo ci) {
        LightTurns turns = this.vanadium$lightTurns;
        if (turns != null) {
            turns.pump();
        }
    }

    @ModifyExpressionValue(method = "tryScheduleUpdate", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;hasLightWork()Z"))
    private boolean vanadium$hasEndedJobs(boolean hasLightWork) {
        LightTurns turns = this.vanadium$lightTurns;
        return hasLightWork || turns != null && turns.hasEndedJobs();
    }

    @Inject(method = "runUpdate", at = @At("HEAD"))
    private void vanadium$settle(CallbackInfo ci) {
        LightTurns turns = this.vanadium$lightTurns;
        if (turns != null) {
            turns.settle();
        }
    }

    @Inject(method = "runUpdate", at = @At("TAIL"))
    private void vanadium$finishBatch(CallbackInfo ci) {
        this.vanadium$work.complete(this.lightTasks.size());
        LightTurns turns = this.vanadium$lightTurns;
        if (turns != null) {
            turns.finishSettled();
        }
    }

    /**
     * Vanilla submits the changes of empty sections with level 0 as well. The dispatcher keeps the order of a chunk's
     * tasks with the same level, and runs them where they join the list for the next batch.
     */
    @Override
    public void vanadium$afterSectionChanges(long chunk, Runnable action) {
        this.taskDispatcher.submit(action, chunk, () -> 0);
    }

    @Override
    public void vanadium$checkBlock(long block) {
        // This class's own method would only submit a task for it.
        super.checkBlock(BlockPos.of(block));
    }

    @Override
    public @Nullable DataLayer vanadium$light(LightLayer layer, long section) {
        return this.vanadium$storage(layer).vanadium$light(section);
    }

    @Override
    public void vanadium$setLight(LightLayer layer, long section, DataLayer light) {
        this.vanadium$storage(layer).vanadium$setLight(section, light);
    }

    @Unique
    private LightStorageAccess vanadium$storage(LightLayer layer) {
        LightEngineAccessor engine = (LightEngineAccessor) this.getLayerListener(layer);
        return (LightStorageAccess) engine.vanadium$storage();
    }
}
