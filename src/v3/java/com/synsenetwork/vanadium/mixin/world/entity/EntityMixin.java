package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.tracking.EntityMotionAccess;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Holds the entity's {@link EntityMotion}. Vanilla keeps its trackers to itself, and makes new ones for an entity. */
@Mixin(Entity.class)
public abstract class EntityMixin implements EntityMotionAccess {
    @Unique
    private @Nullable EntityMotion vanadium$motion;

    @Override
    public @Nullable EntityMotion vanadium$motion() {
        return this.vanadium$motion;
    }

    @Override
    public void vanadium$setMotion(EntityMotion motion) {
        this.vanadium$motion = motion;
    }
}
