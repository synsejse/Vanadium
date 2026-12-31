package com.synsenetwork.vanadium.integration;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/** A block change that a client is told of. */
record BlockUpdate(BlockPos pos, BlockState state) {
    /** What a packet carries: the one of a single-block update, each of a section's update, or none. */
    static List<BlockUpdate> of(Packet<?> packet) {
        return switch (packet) {
            case ClientboundBlockUpdatePacket update ->
                    List.of(new BlockUpdate(update.getPos(), update.getBlockState()));
            case ClientboundSectionBlocksUpdatePacket section -> {
                List<BlockUpdate> updates = new ArrayList<>();
                // runUpdates reuses one mutable position.
                section.runUpdates((pos, state) -> updates.add(new BlockUpdate(pos.immutable(), state)));
                yield updates;
            }
            default -> List.of();
        };
    }
}
