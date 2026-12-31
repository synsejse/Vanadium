package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.spawning.LocalMobCapCalculatorAccess;
import com.synsenetwork.vanadium.spawning.PlayerMobCaps;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mobs are counted, and spawn, in several chunks at a time. While their level has {@link PlayerPositions},
 * {@link PlayerMobCaps} keeps the counts; otherwise vanilla's maps do, for one caller at a time.
 */
@Mixin(LocalMobCapCalculator.class)
public abstract class LocalMobCapCalculatorMixin implements LocalMobCapCalculatorAccess {
    @Unique
    private @Nullable PlayerMobCaps vanadium$caps;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$locatePlayers(ChunkMap chunkMap, CallbackInfo ci) {
        PlayerPositions players = ((PlayerPositionsAccess) chunkMap.level).vanadium$playerPositions();
        this.vanadium$caps = players == null ? null : new PlayerMobCaps(players);
    }

    @Override
    public @Nullable PlayerMobCaps vanadium$caps() {
        return this.vanadium$caps;
    }

    @WrapMethod(method = "addMob")
    private void vanadium$addMob(ChunkPos pos, MobCategory category, Operation<Void> original) {
        if (this.vanadium$caps != null) {
            this.vanadium$caps.addMob(pos, category);
            return;
        }

        synchronized (this) {
            original.call(pos, category);
        }
    }

    @WrapMethod(method = "canSpawn")
    private boolean vanadium$canSpawn(MobCategory category, ChunkPos pos, Operation<Boolean> original) {
        if (this.vanadium$caps != null) {
            return this.vanadium$caps.canSpawn(category, pos);
        }

        synchronized (this) {
            return original.call(category, pos);
        }
    }
}
