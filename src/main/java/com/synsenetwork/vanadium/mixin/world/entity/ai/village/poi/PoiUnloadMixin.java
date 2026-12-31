package com.synsenetwork.vanadium.mixin.world.entity.ai.village.poi;

import com.mojang.serialization.Codec;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.ChunkIOErrorReporter;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * C2ME's POI unloading ({@code chunkSystem.allowPOIUnloading}, on by default) runs when a chunk downgrades below its
 * first status, on the server thread's executor: {@code c2me$unloadPoi} asks the merged {@code c2me$shouldUnloadPoi},
 * then flushes the column and removes its sections from storage, telling nobody: a village centre in the column would
 * stay a source of the distance graph until a nearby update, then vanish, where vanilla (which never unloads POI) keeps
 * it as long as it is occupied.
 * <p> This adds a veto to C2ME's own answer, never overriding a "keep": while any section of the column is a village
 * centre (an occupied village POI, the graph's only kind of source; every vanilla type with tickets is a village type,
 * so this also covers every claimed ticket). A vetoed column simply stays loaded, as in vanilla, until C2ME asks again
 * on a later downgrade of the chunk. A column that is removed therefore holds no source, and removing it changes no
 * level in the graph.
 * <p>
 * The method comes from C2ME's chunk-system rewrite: {@code require = 0} for a C2ME without it (then nothing unloads
 * POI), and {@code VanadiumMixinPlugin} fails the transformation if it exists but this did not bind. Priority above
 * C2ME's default, which merges it.
 */
@Mixin(value = PoiManager.class, priority = 1100)
public abstract class PoiUnloadMixin extends SectionStorage<PoiSection, PoiSection.Packed> {
    protected PoiUnloadMixin(SimpleRegionStorage storage, Codec<PoiSection.Packed> codec,
                             Function<PoiSection, PoiSection.Packed> packer,
                             BiFunction<PoiSection.Packed, Runnable, PoiSection> unpacker,
                             Function<Runnable, PoiSection> factory, RegistryAccess registryAccess,
                             ChunkIOErrorReporter errorReporter, LevelHeightAccessor levelHeightAccessor) {
        super(storage, codec, packer, unpacker, factory, registryAccess, errorReporter, levelHeightAccessor);
    }

    @Shadow
    private boolean isVillageCenter(long sectionPos) {
        throw new AssertionError();
    }

    @Inject(method = "c2me$shouldUnloadPoi", require = 0, cancellable = true, at = @At("RETURN"))
    private void vanadium$keepResident(ChunkPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.vanadium$holdsVillageCenter(pos)) {
            cir.setReturnValue(false);
        }
    }

    /** Reads only installed sections ({@code isVillageCenter} uses the non-loading {@code get}); takes no monitor. */
    @Unique
    private boolean vanadium$holdsVillageCenter(ChunkPos pos) {
        for (int y = this.levelHeightAccessor.getMinSectionY(); y <= this.levelHeightAccessor.getMaxSectionY(); y++) {
            if (this.isVillageCenter(SectionPos.asLong(pos.x(), y, pos.z()))) {
                return true;
            }
        }
        return false;
    }
}
