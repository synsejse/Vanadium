package com.synsenetwork.vanadium.mixin.world.level.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.spatial.SectionCrowd;
import com.synsenetwork.vanadium.spatial.SectionCrowdAccess;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla tests the box of every entity in the section for each query, and every mob asks for its neighbours in every
 * tick. In a crowded section the {@link SectionCrowd} knows who is near.
 */
@Mixin(EntitySection.class)
public abstract class EntitySectionMixin<T extends EntityAccess> implements SectionCrowdAccess<T> {
    @Shadow
    @Final
    private ClassInstanceMultiMap<T> storage;

    @Unique
    private SectionCrowd<T> vanadium$crowd;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createCrowd(Class<T> entityClass, Visibility chunkStatus, CallbackInfo ci) {
        this.vanadium$crowd = new SectionCrowd<>(this.storage);
    }

    @Override
    public SectionCrowd<T> vanadium$crowd() {
        return this.vanadium$crowd;
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void vanadium$addToCrowd(T entity, CallbackInfo ci) {
        this.vanadium$crowd.added(entity);
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void vanadium$removeFromCrowd(T entity, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            this.vanadium$crowd.removed(entity);
        }
    }

    @WrapMethod(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)"
            + "Lnet/minecraft/util/Continuation;")
    private Continuation vanadium$getNearEntities(AABB bb, AbortableIterationConsumer<T> entities,
                                                  Operation<Continuation> original) {
        Continuation result = this.vanadium$crowd.query(bb, entities);
        return result != null ? result : original.call(bb, entities);
    }

    @WrapMethod(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;"
            + "Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/Continuation;")
    private <U extends T> Continuation vanadium$getNearEntitiesOfType(EntityTypeTest<T, U> type, AABB bb,
                                                                      AbortableIterationConsumer<? super U> consumer,
                                                                      Operation<Continuation> original) {
        Continuation result = this.vanadium$crowd.query(type, bb, consumer);
        return result != null ? result : original.call(type, bb, consumer);
    }
}
