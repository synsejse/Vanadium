package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.structure.RingPositions;
import com.synsenetwork.vanadium.structure.RingPositionsAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Vanilla only offers the positions of strongholds by waiting for them. The constructor of a level begins the searches
 * and fills the maps before any other thread knows the state, so only the searches are still going on afterwards.
 */
@Mixin(ChunkGeneratorStructureState.class)
public abstract class RingPositionsMixin implements RingPositionsAccess {
    @Shadow
    @Final
    private Map<ConcentricRingsStructurePlacement, CompletableFuture<List<ChunkPos>>> ringPositions;

    /** Set together with vanilla's maps. */
    @Unique
    private RingPositions vanadium$ringPositions;

    @Shadow
    public abstract void ensureStructuresGenerated();

    @Inject(method = "generatePositions", at = @At("RETURN"))
    private void vanadium$noteSearches(CallbackInfo ci) {
        this.vanadium$ringPositions = new RingPositions(this.ringPositions.values());
    }

    @Override
    public RingPositions vanadium$ringPositions() {
        this.ensureStructuresGenerated();
        return this.vanadium$ringPositions;
    }
}
