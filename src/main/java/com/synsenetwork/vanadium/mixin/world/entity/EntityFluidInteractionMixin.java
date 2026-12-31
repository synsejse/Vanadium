package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityFluidInteraction;
import net.minecraft.world.level.material.Fluid;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

/**
 * Vanilla's {@code getFluidHeight} (every entity's fluid update calls it twice through {@code isInFluid}, and
 * {@code isInLava}, floating and swimming checks again) walks its tracker list with an {@code ArrayList}
 * iterator, which JFR allocation samples at 9ddf48f showed escaping (1.6% of sampled bytes in the dense
 * mixed bench). This is the same scan as an indexed loop: the same trackers in the same order, the same
 * comparison and tag test. Vanilla's method runs instead while {@code fastPaths} is off. Neither Lithium nor
 * C2ME touches this class.
 */
@Mixin(EntityFluidInteraction.class)
public abstract class EntityFluidInteractionMixin {
    @Shadow
    @Final
    private List<EntityFluidInteraction.Tracker> fluidTrackers;

    @WrapMethod(method = "getFluidHeight")
    private double vanadium$getFluidHeight(TagKey<Fluid> fluid, Operation<Double> original) {
        if (!Vanadium.config().fastPaths) {
            return original.call(fluid);
        }
        return this.vanadium$maxHeight(fluid);
    }

    @Unique
    private double vanadium$maxHeight(TagKey<Fluid> fluid) {
        List<EntityFluidInteraction.Tracker> trackers = this.fluidTrackers;
        double height = 0.0;
        for (int i = 0, size = trackers.size(); i < size; i++) {
            EntityFluidInteraction.Tracker tracker = trackers.get(i);
            if (tracker.height > height && tracker.fluidType.is(fluid)) {
                height = tracker.height;
            }
        }
        return height;
    }
}
