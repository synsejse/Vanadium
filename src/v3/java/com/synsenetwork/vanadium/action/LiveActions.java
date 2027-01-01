package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.player.PlayerMovement;
import com.synsenetwork.vanadium.player.PlayerMovementAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.ReportedException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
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

    /** What a client sends while it does nothing but walk, sprint, look around and dig. The rest waits for its tick. */
    @Override
    public boolean canHandleNow(Packet<?> packet) {
        return switch (packet) {
            case ServerboundMovePlayerPacket _, ServerboundClientTickEndPacket _, ServerboundPunchPacket _,
                    ServerboundPlayerInputPacket _, ServerboundChunkBatchReceivedPacket _ -> true;
            case ServerboundPlayerCommandPacket command -> switch (command.getAction()) {
                case START_SPRINTING, STOP_SPRINTING -> true;
                default -> false;
            };
            case ServerboundPlayerActionPacket action -> this.canActNow(action);
            default -> false;
        };
    }

    private boolean canActNow(ServerboundPlayerActionPacket packet) {
        ServerPlayer player = this.listener.player;
        if (player.getClass() != ServerPlayer.class || !player.gameMode.isSurvival()) {
            return false;
        }
        return switch (packet.getAction()) {
            case START_DESTROY_BLOCK, ABORT_DESTROY_BLOCK, CHANGE_DESTROY_DIRECTION -> true;
            case STOP_DESTROY_BLOCK -> this.isLoaded(packet.getPos())
                    && ((DiggingAccess) player.gameMode).vanadium$canFinish(packet.getPos());
            default -> false;
        };
    }

    @Override
    public boolean hasReadyMove() {
        PlayerMovement movement = ((PlayerMovementAccess) this.listener).vanadium$movement();
        return movement != null && movement.hasReadyMove();
    }

    /** The way a queued packet takes, with its check for a connection that ends and its handling of errors. */
    @Override
    @SuppressWarnings("unchecked")
    public void handle(Packet<?> packet) {
        if (!this.listener.shouldHandleMessage(packet)) {
            return;
        }
        // It came to this listener, or is one that it has queued.
        Packet<ServerGamePacketListener> play = (Packet<ServerGamePacketListener>) packet;
        try {
            play.handle(this.listener);
        } catch (Exception failure) {
            // The same failure boundary as PacketProcessor's private queued packet.
            if (failure instanceof ReportedException reported && reported.getCause() instanceof OutOfMemoryError) {
                throw PacketUtils.makeReportedException(failure, play, this.listener);
            }
            this.listener.onPacketError(packet, failure);
        }
    }

    /**
     * Also the chunks beside one at whose edge the block was: its other half can be there, and the client has
     * predicted that, too.
     */
    @Override
    public void sendChanges(BlockPos pos) {
        ChunkChangesAccess chunks = (ChunkChangesAccess) this.listener.player.level().getChunkSource();
        int maxX = SectionPos.blockToSectionCoord(pos.getX() + 1);
        int maxZ = SectionPos.blockToSectionCoord(pos.getZ() + 1);
        for (int chunkX = SectionPos.blockToSectionCoord(pos.getX() - 1); chunkX <= maxX; chunkX++) {
            for (int chunkZ = SectionPos.blockToSectionCoord(pos.getZ() - 1); chunkZ <= maxZ; chunkZ++) {
                chunks.vanadium$sendChanges(chunkX, chunkZ);
            }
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
