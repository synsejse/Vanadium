package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla finds the bounds of a structure when it is first asked for them, from pieces that move once they are placed.
 * Workers ask for them, too. So they are found here, before the step ends that creates or loads the starts of a chunk,
 * when no other chunk can see these yet. From then on a start only returns what it has kept.
 */
@Mixin(ServerLevel.class)
public abstract class StructureBoundsMixin {
    /** Also before there is a {@code VanadiumServer}, because later chunks look at these starts from workers. */
    @Inject(method = "onStructureStartsAvailable", at = @At("HEAD"))
    private void vanadium$findBounds(ChunkAccess chunk, CallbackInfo ci) {
        for (StructureStart start : chunk.getAllStarts().values()) {
            if (start.isValid()) {
                start.getBoundingBox();
            }
        }
    }
}
