package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** What decides whether vanilla has to look for a gateway's exit, and its search within one chunk. Server thread. */
@Mixin(TheEndGatewayBlockEntity.class)
public interface TheEndGatewayAccessor {
    /** Null before the first journey through a gateway that the dragon fight has made. */
    @Accessor("exitPortal")
    @Nullable BlockPos vanadium$exit();

    /** Whether travellers arrive in the exit itself, and not beside it. */
    @Accessor("exactTeleport")
    boolean vanadium$isExact();

    /** Null if the chunk has no end stone that somebody can stand on. */
    @Invoker("findValidSpawnInChunk")
    static @Nullable BlockPos vanadium$findGround(LevelChunk chunk) {
        throw new AssertionError();
    }
}
