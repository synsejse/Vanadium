package com.synsenetwork.vanadium.action;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import org.jspecify.annotations.Nullable;

/**
 * The live player and level of one connection. An interface so that tests of {@link PredictedActions} need no world.
 * Server thread. None of it loads a chunk, except what vanilla does in {@link #handle}.
 */
interface ActionHost {
    /** What a worker can check of the input, or null if vanilla has to handle it at once. */
    @Nullable BreakInput capture(ServerboundPlayerActionPacket packet);

    boolean isLoaded(BlockPos pos);

    /** Whether the live block is still the one that was captured. */
    boolean isUnchanged(BreakInput input);

    /**
     * Whether vanilla can handle a packet before the tick it is queued for, with the same outcome. If not, it stays
     * in its place, and so does all behind it.
     */
    boolean canHandleNow(Packet<?> packet);

    /** Whether a turn has worked out a move that hasn't been handled yet. */
    boolean hasReadyMove();

    /** Has vanilla handle a packet of this connection as its queue does, with all its checks. */
    void handle(Packet<?> packet);

    /** Sends everyone what has changed around a block, with what else has changed in those chunks. */
    void sendChanges(BlockPos pos);

    /** Sends the block as it is, or nothing if it isn't loaded: then the client gets it with its chunk. */
    void correctBlock(BlockPos pos);

    /** Sends the whole inventory as it is. */
    void correctInventory();
}
