package com.synsenetwork.vanadium.mixin.world.level.levelgen.densityfunction;

import com.synsenetwork.vanadium.generation.DensityCompiler;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctionCompiler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla compiles one function at a time, and whoever looks up a sampler may have to wait for it. */
@Mixin(DensityFunctionCompiler.class)
public abstract class DensityFunctionCompilerMixin {
    @Unique
    private DensityCompiler vanadium$compiler;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createCompiler(DensityFunction.CompileContext context, CallbackInfo ci) {
        this.vanadium$compiler = new DensityCompiler(context);
    }

    /**
     * @author Vanadium
     * @reason the samplers and the numbers of their caches are in {@link DensityCompiler}. Vanilla's body would number
     * other caches the same.
     */
    @Overwrite
    public DensitySampler getSampler(DensityFunction function) {
        return this.vanadium$compiler.sampler(function);
    }
}
