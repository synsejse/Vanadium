package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

/**
 * Vanilla's place at a bed, an anchor or a forced respawn point, whose surroundings have to be loaded. Server thread.
 */
@Mixin(ServerPlayer.class)
public interface RespawnPointInvoker {
    /** @param spendCharge whether an anchor loses a charge */
    @Invoker("findRespawnAndUseSpawnBlock")
    static Optional<?> vanadium$findPlace(ServerLevel level, ServerPlayer.RespawnConfig config, boolean spendCharge) {
        throw new AssertionError();
    }
}
