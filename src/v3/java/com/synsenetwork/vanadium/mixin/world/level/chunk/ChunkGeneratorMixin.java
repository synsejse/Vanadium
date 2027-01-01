package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.concurrent.Executor;

/** Vanilla fills the biomes of new chunks on as many threads as there are processors, beside the simulation's. */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorMixin {
    @ModifyArg(method = "createBiomes", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;"
                    + "Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"), index = 1)
    private Executor vanadium$createBiomesInTurns(Executor minecraft) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium == null ? minecraft
                : vanadium.generation().executor(GenerationTurns.Step.BIOMES, minecraft);
    }
}
