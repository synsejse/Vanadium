package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Vanilla fills the biomes of new chunks on as many threads as there are processors, beside the simulation's. */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorMixin {
    @WrapOperation(method = "createBiomes", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;"
                    + "Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<ChunkAccess> vanadium$createBiomesInTurns(Supplier<ChunkAccess> kernel,
            Executor minecraft, Operation<CompletableFuture<ChunkAccess>> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium == null ? original.call(kernel, minecraft)
                : vanadium.generation().supply(GenerationTurns.Step.BIOMES, kernel, minecraft);
    }
}
