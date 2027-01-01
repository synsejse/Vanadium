package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.ReportedException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DryVegetationBlock;
import net.minecraft.world.level.block.FlowerBlock;
import net.minecraft.world.level.block.TallGrassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/** Vanilla's side of a connection's block actions. Asks for the player each time, as a respawn replaces them. */
record LiveActions(ServerGamePacketListenerImpl listener) implements ActionHost {
    /** What vanilla allows beyond the player's own range, because both sides see the player somewhere else. */
    private static final double RANGE_TOLERANCE = 1.0;

    @Override
    public @Nullable BreakInput capture(ServerboundPlayerActionPacket packet) {
        ServerPlayer player = this.listener.player;
        ServerLevel level = player.level();
        WorldSimulation simulation = WorldSimulation.of(level);
        if (packet.getAction() != ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK || simulation == null
                || !this.listener.hasClientLoaded() || player.getClass() != ServerPlayer.class
                || player.isSpectator() || player.getMainHandItem().isEnchanted()) {
            return null;
        }

        BlockPos pos = packet.getPos();
        BlockState state = this.loadedState(pos);
        if (state == null || !isSimplePlant(state.getBlock()) || state.getDestroySpeed(level, pos) != 0.0F) {
            return null;
        }
        return new BreakInput(simulation.columns()::view, pos, Block.getId(state), player.getEyePosition(),
                player.blockInteractionRange() + RANGE_TOLERANCE);
    }

    /** One that does nothing when it is hit. By exact class, as a subclass, such as a mod's, may do more. */
    private static boolean isSimplePlant(Block block) {
        Class<?> type = block.getClass();
        return type == TallGrassBlock.class || type == FlowerBlock.class || type == DryVegetationBlock.class;
    }

    private @Nullable BlockState loadedState(BlockPos pos) {
        LevelChunk chunk = this.listener.player.level().getChunkSource().getChunkNow(
                SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getZ()));
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    @Override
    public boolean isLoaded(BlockPos pos) {
        return this.loadedState(pos) != null;
    }

    @Override
    public boolean isUnchanged(BreakInput input) {
        BlockState state = this.loadedState(input.pos());
        return state != null && Block.getId(state) == input.stateId();
    }

    /** The way a queued packet takes, with its check for a connection that ends and its handling of errors. */
    @Override
    public void replay(ServerboundPlayerActionPacket packet) {
        if (!this.listener.shouldHandleMessage(packet)) {
            return;
        }
        try {
            packet.handle(this.listener);
        } catch (Exception failure) {
            // The same failure boundary as PacketProcessor's private queued packet.
            if (failure instanceof ReportedException reported && reported.getCause() instanceof OutOfMemoryError) {
                throw PacketUtils.makeReportedException(failure, packet, this.listener);
            }
            this.listener.onPacketError(packet, failure);
        }
    }

    @Override
    public void correctBlock(BlockPos pos) {
        BlockState state = this.loadedState(pos);
        if (state != null) {
            this.listener.send(new ClientboundBlockUpdatePacket(pos, state));
        }
    }

    @Override
    public void correctInventory() {
        this.listener.player.containerMenu.sendAllDataToRemote();
    }
}
