package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.randomtick.RandomTicks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla's random ticks keep no chunk. Ours are drawn ahead, and have to let go of one that is unloaded. */
@Mixin(LevelChunk.class)
public abstract class ChunkRandomTicksMixin {
    @Shadow
    @Final
    private Level level;

    /** Vanilla sets this to false only once the chunk can't come back. */
    @Inject(method = "setLoaded", at = @At("HEAD"))
    private void vanadium$forgetTicks(boolean loaded, CallbackInfo ci) {
        RandomTicks ticks = !loaded && this.level instanceof ServerLevel serverLevel ? RandomTicks.of(serverLevel)
                : null;
        if (ticks != null) {
            ticks.unload((LevelChunk) (Object) this);
        }
    }
}
