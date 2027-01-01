package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.light.LightEngineAccess;
import com.synsenetwork.vanadium.light.LightSection;
import com.synsenetwork.vanadium.light.LightSectionsAccess;
import com.synsenetwork.vanadium.light.LightTurns;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Offers {@link LightTurns} each block that has changed for the light, before vanilla's engine hears of it. Vanilla
 * only gets here if the two blocks differ in their light, so all other changes cost nothing.
 */
@Mixin(LevelChunk.class)
public abstract class LightEditMixin implements LightSectionsAccess {
    /** Null until light near the chunk is solved for the first time. */
    @Unique
    private @Nullable LightSection @Nullable [] vanadium$lightSections;

    @Override
    public @Nullable LightSection[] vanadium$lightSections() {
        @Nullable LightSection[] sections = this.vanadium$lightSections;
        if (sections == null) {
            sections = new LightSection[((LevelChunk) (Object) this).getSectionsCount()];
            this.vanadium$lightSections = sections;
        }
        return sections;
    }

    @WrapOperation(method = "setBlockState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;"
                    + "checkBlock(Lnet/minecraft/core/BlockPos;)V"))
    private void vanadium$takeLightEdit(LevelLightEngine engine, BlockPos pos, Operation<Void> original,
            @Local(ordinal = 0) BlockState after, @Local(ordinal = 1) BlockState before) {
        @Nullable LightSection[] sections = this.vanadium$lightSections;
        if (sections != null) {
            sections[((LevelChunk) (Object) this).getSectionIndex(pos.getY())] = null;
        }

        LightTurns turns = engine instanceof LightEngineAccess access ? access.vanadium$lightTurns() : null;
        if (turns == null || !turns.take(pos, before, after)) {
            original.call(engine, pos);
        }
    }
}
