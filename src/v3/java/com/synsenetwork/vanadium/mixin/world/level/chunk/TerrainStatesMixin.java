package com.synsenetwork.vanadium.mixin.world.level.chunk;

import com.synsenetwork.vanadium.generation.TerrainStatesAccess;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Vanilla locks and unlocks a section for each block that is set. The thread that has it through {@link TerrainWrites}
 * passes {@code acquire} and {@code release}, which {@link SnapshotDetectorMixin} replaces.
 */
@Mixin(PalettedContainer.class)
public abstract class TerrainStatesMixin implements TerrainStatesAccess {
    @Unique
    private @Nullable TerrainWrites vanadium$terrainWrites;

    @Override
    public @Nullable TerrainWrites vanadium$terrainWrites() {
        return this.vanadium$terrainWrites;
    }

    @Override
    public void vanadium$setTerrainWrites(@Nullable TerrainWrites writes) {
        this.vanadium$terrainWrites = writes;
    }
}
