package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.concurrent.Executor;

/** Vanilla builds the terrain of new chunks on as many threads as there are processors, beside the simulation's. */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {
    @ModifyArg(method = "buildTerrain", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;"
                    + "Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"), index = 1)
    private Executor vanadium$buildTerrainInTurns(Executor minecraft) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium == null ? minecraft
                : vanadium.generation().executor(GenerationTurns.Step.TERRAIN, minecraft);
    }
}
