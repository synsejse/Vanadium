package com.synsenetwork.vanadium.mixin.world.level.dimension.end;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The dragon fight reads its arena only when all of it is loaded. */
@Mixin(EnderDragonFight.class)
public abstract class EnderDragonFightMixin {
    @Shadow
    @Final
    private static int ARENA_SIZE_CHUNKS;

    @Shadow
    private ServerLevel level;

    @Shadow
    private BlockPos origin;

    @Shadow
    private boolean skipArenaLoadedCheck;

    /**
     * Vanilla looks at one edge of the arena only, and the search for the exit portal then waits for the rest of it.
     */
    @ModifyReturnValue(method = "isArenaLoaded", at = @At("RETURN"))
    private boolean vanadium$isWholeArenaLoaded(boolean loaded) {
        if (!loaded || this.skipArenaLoadedCheck) {
            return loaded;
        }
        return ChunkPos.rangeClosed(ChunkPos.containing(this.origin), ARENA_SIZE_CHUNKS)
                .allMatch(chunk -> this.level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null);
    }

    /**
     * The dragon has given its experience, and the next gateway is taken off the list before its place is looked at.
     */
    @Inject(method = "setDragonKilled", at = @At("HEAD"))
    private void vanadium$killOnce(EnderDragon dragon, CallbackInfo ci) {
        TickAttempt.commit();
    }
}
