package com.synsenetwork.vanadium.mixin.world.level.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.entity.CrowdedSectionsAccess;
import com.synsenetwork.vanadium.entity.EntitySectionIndex;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Crowded sections get their box-query grids here: on the server thread after the level's entity and block
 * entity ticks, when no entity box is being written (see {@code CrowdedSections}).
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin<T extends EntityAccess> {
    @Shadow
    @Final
    private EntitySectionStorage<T> sectionStorage;

    @Shadow
    @Final
    @Mutable
    private Set<UUID> knownUuids;

    @Shadow
    @Final
    private EntityPersistentStorage<T> permanentStorage;

    /** Drops, orbs and projectiles are spawned and removed on every worker. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.knownUuids = ConcurrentHashMap.newKeySet();
    }

    /**
     * Drops, orbs and projectiles are added while others tick, and those find an entity as soon as it is in its
     * section: an orb was picked up before it was completely added, and then stayed with the clients for good.
     */
    @WrapMethod(method = "addEntity")
    private boolean vanadium$addWhole(T entity, boolean loaded, Operation<Boolean> original) {
        long section = SectionPos.asLong(entity.blockPosition());
        EntitySectionIndex.LOCKS.lock(section, section);
        try {
            return original.call(entity, loaded);
        } finally {
            EntitySectionIndex.LOCKS.unlock(section, section);
        }
    }

    /** Only when it can be removed again, by the callback that waits for the lock above. */
    @WrapOperation(method = "addEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntitySection;add("
                    + "Lnet/minecraft/world/level/entity/EntityAccess;)V"))
    private void vanadium$addLater(EntitySection<T> section, EntityAccess entity, Operation<Void> original) {
    }

    @WrapOperation(method = "addEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntityAccess;setLevelCallback("
                    + "Lnet/minecraft/world/level/entity/EntityInLevelCallback;)V"))
    private void vanadium$addNow(EntityAccess entity, EntityInLevelCallback callback, Operation<Void> original,
                                 @Local(argsOnly = true) T added, @Local EntitySection<T> section) {
        original.call(entity, callback);
        section.add(added);
    }

    /** One chunk's entities at a time during an autosave, until {@code /save-off}. */
    @WrapOperation(method = "autoSave", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;forEach(Lit/unimi/dsi/fastutil/longs/LongConsumer;)V"))
    private void vanadium$saveInSpareTime(LongSet chunks, LongConsumer save, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.spareTime().isAutosaving()) {
            original.call(chunks, save);
            return;
        }

        LongIterator rest = chunks.iterator();
        vanadium.spareTime().add(() -> {
            if (!rest.hasNext() || this.permanentStorage instanceof EntityStorage storage && storage.level.noSave) {
                return false;
            }

            save.accept(rest.nextLong());
            return true;
        });
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void vanadium$refreshCrowdGrids(CallbackInfo ci) {
        CrowdedSectionsAccess crowds = (CrowdedSectionsAccess) this.sectionStorage;
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && Vanadium.config().crowdedSectionIndex) {
            crowds.vanadium$refreshCrowds(vanadium.ownership()::unprotectedWrites);
        } else {
            crowds.vanadium$clearCrowds();
        }
    }
}
