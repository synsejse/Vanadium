package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.save.EntitySavesAccess;
import com.synsenetwork.vanadium.save.LevelEntitiesAccess;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Gives a flushed save the level's entities, and has it end before a level's files close. */
@Mixin(ServerLevel.class)
public abstract class LevelEntitiesMixin implements LevelEntitiesAccess {
    @Shadow
    @Final
    private PersistentEntitySectionManager<Entity> entityManager;

    @Override
    public EntitySavesAccess vanadium$entitySaves() {
        return (EntitySavesAccess) this.entityManager;
    }

    /** Vanilla saves the level and waits for its files here. A server that stops has no flushed save running by now. */
    @Inject(method = "close", at = @At("HEAD"))
    private void vanadium$finishFlush(CallbackInfo ci) {
        WorldSavesAccess.of(((ServerLevel) (Object) this).getServer()).finish();
    }
}
