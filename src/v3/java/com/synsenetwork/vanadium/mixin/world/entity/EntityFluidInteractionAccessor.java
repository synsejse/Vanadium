package com.synsenetwork.vanadium.mixin.world.entity;

import net.minecraft.world.entity.EntityFluidInteraction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** The fluids that an entity is in, or was in at the last update, which vanilla only tells by tag. */
@Mixin(EntityFluidInteraction.class)
public interface EntityFluidInteractionAccessor {
    /** Vanilla's own list, whose element type is private to it. */
    @Accessor("fluidTrackers")
    List<?> vanadium$fluidTrackers();
}
