package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.PointSavesAccess;
import com.synsenetwork.vanadium.save.SaveFailuresAccess;
import com.synsenetwork.vanadium.save.SavedDataAccess;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Saves each part of a level also if another one fails. In vanilla a chunk that can't be written keeps the level's
 * entities, and all levels after it, from being saved.
 */
@Mixin(ServerLevel.class)
public abstract class LevelSavesMixin {
    /** Vanilla only logs the files that it can't write. The flush behind it tries them again and fails. */
    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;saveLevelData(Z)V"))
    private void vanadium$saveData(ServerLevel level, boolean flush, Operation<Void> original) {
        this.vanadium$attempt("the data of ", () -> {
            original.call(level, flush);
            if (flush) {
                ((SavedDataAccess) level.getDataStorage()).vanadium$startFlush().join();
            }
        });
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;save(Z)V"))
    private void vanadium$saveChunks(ServerChunkCache chunks, boolean flush, Operation<Void> original) {
        this.vanadium$attempt("the chunks of ", () -> original.call(chunks, flush));
        this.vanadium$attempt("the points of interest of ", () -> {
            int incomplete = ((PointSavesAccess) chunks.getPoiManager()).vanadium$incomplete().size();
            if (incomplete > 0) {
                throw new IllegalStateException("The points of interest of " + incomplete
                        + " chunks could not be encoded. Earlier messages have the reasons");
            }
        });
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;saveAll()V"))
    private void vanadium$flushEntities(PersistentEntitySectionManager<Entity> entities, Operation<Void> original) {
        this.vanadium$attempt("the entities of ", () -> original.call(entities));
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;autoSave()V"))
    private void vanadium$saveEntities(PersistentEntitySectionManager<Entity> entities, Operation<Void> original) {
        this.vanadium$attempt("the entities of ", () -> original.call(entities));
    }

    @Unique
    private void vanadium$attempt(String part, Runnable save) {
        ServerLevel level = (ServerLevel) (Object) this;
        SaveFailuresAccess.of(level.getServer()).attempt(part + level.dimension().identifier(), save);
    }
}
