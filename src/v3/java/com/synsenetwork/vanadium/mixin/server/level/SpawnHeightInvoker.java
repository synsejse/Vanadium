package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Vanilla's last resort when its search for a place around the world's spawn finds none. The chunks around the column
 * have to be loaded: one that is missing counts as free. Server thread.
 */
@Mixin(PlayerSpawnFinder.class)
public interface SpawnHeightInvoker {
    /** Up to the first place that is free of blocks and liquids, and then down to what is below it. */
    @Invoker("fixupSpawnHeight")
    static Vec3 vanadium$settle(CollisionGetter level, BlockPos start) {
        throw new AssertionError();
    }
}
