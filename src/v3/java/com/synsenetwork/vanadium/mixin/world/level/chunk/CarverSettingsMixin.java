package com.synsenetwork.vanadium.mixin.world.level.chunk;

import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Supplier;

/**
 * The terrain jobs of all chunks around this one ask it for the carvers that start here, on several threads at once.
 * Vanilla reads the field again after it has looked whether it is set, and nothing orders the two reads.
 */
@Mixin(ChunkAccess.class)
public abstract class CarverSettingsMixin {
    /** The immutable registry entry for this source chunk. Concurrent misses can find the same entry twice. */
    @Unique
    private volatile @Nullable BiomeGenerationSettings vanadium$carvers;

    /**
     * Any thread. Those that miss it together each look the biome up, and nobody waits.
     *
     * @author Vanadium
     * @reason each caller goes on with the settings that it has read or looked up itself
     */
    @Overwrite
    public BiomeGenerationSettings carverBiome(Supplier<BiomeGenerationSettings> source) {
        BiomeGenerationSettings known = this.vanadium$carvers;
        if (known != null) {
            return known;
        }

        BiomeGenerationSettings settings = source.get();
        this.vanadium$carvers = settings;
        return settings;
    }
}
