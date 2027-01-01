package com.synsenetwork.vanadium.action;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import org.jspecify.annotations.Nullable;

/**
 * The live player and level of one connection. An interface so that tests of {@link PredictedActions} need no world.
 * Server thread. None of it loads a chunk, except what vanilla does in {@link #replay}.
 */
interface ActionHost {
    /** What a worker can check of the input, or null if vanilla has to handle it at once. */
    @Nullable BreakInput capture(ServerboundPlayerActionPacket packet);

    boolean isLoaded(BlockPos pos);

    /** Whether the live block is still the one that was captured. */
    boolean isUnchanged(BreakInput input);

    /** Has vanilla handle the input as if it had just arrived, which checks everything else about it. */
    void replay(ServerboundPlayerActionPacket packet);

    /** Sends the block as it is, or nothing if it isn't loaded: then the client gets it with its chunk. */
    void correctBlock(BlockPos pos);

    /** Sends the whole inventory as it is. */
    void correctInventory();
}
