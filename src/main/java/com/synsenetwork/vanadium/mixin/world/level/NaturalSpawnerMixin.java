package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.synsenetwork.vanadium.spawning.ParallelSpawnCount;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.NaturalSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Counts mobs in slices ({@link ParallelSpawnCount}). */
@Mixin(NaturalSpawner.class)
public abstract class NaturalSpawnerMixin {
    @ModifyExpressionValue(method = "createState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getAllEntities()Ljava/lang/Iterable;"))
    private static Iterable<Entity> vanadium$countSlice(Iterable<Entity> original) {
        return ParallelSpawnCount.entitiesForCount(original);
    }
}
