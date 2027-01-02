package com.synsenetwork.vanadium.boundary.mixin.server.level;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.entity.LevelEntityGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The level's entities are the server thread's, to add and to look for. {@code WorldSimulation.tick} itself refuses to
 * tick one on another thread.
 *
 * <p>So is its structure manager. A check that runs vanilla's search on a thread of its own gets another one here.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelGuardMixin {
    @Inject(method = "addEntity", at = @At("HEAD"))
    private void vanadium$guardAdd(CallbackInfoReturnable<Boolean> cir) {
        WorkerBoundary.keepOut("ServerLevel.addEntity");
    }

    @Inject(method = "getEntities()Lnet/minecraft/world/level/entity/LevelEntityGetter;", at = @At("HEAD"))
    private void vanadium$guardQuery(CallbackInfoReturnable<LevelEntityGetter<Entity>> cir) {
        WorkerBoundary.keepOut("ServerLevel.getEntities");
    }

    @Inject(method = "structureManager", at = @At("HEAD"), cancellable = true)
    private void vanadium$usePrivateStructures(CallbackInfoReturnable<StructureManager> cir) {
        StructureManager structures = WorkerBoundary.privateStructures();
        if (structures != null) {
            cir.setReturnValue(structures);
        }
    }
}
