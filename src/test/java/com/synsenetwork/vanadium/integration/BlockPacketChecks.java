package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Blocks that a player breaks, in creative and in survival mode, are gone and are sent to them, one or several. */
final class BlockPacketChecks {
    private static final BlockPos ORIGIN = new BlockPos(1000, 100, 1000);

    /** Long enough to break dirt by hand. */
    private static final int BREAKING_TICKS = 40;

    /** A connection that keeps what it is told to send. */
    private static final class PacketLog extends ServerGamePacketListenerImpl {
        private final List<Packet<?>> packets = new ArrayList<>();

        PacketLog(MinecraftServer server, ServerPlayer player, GameProfile profile) {
            super(server, new Connection(PacketFlow.SERVERBOUND), player,
                    CommonListenerCookie.createInitial(profile, false));
        }

        @Override
        public void send(Packet<?> packet) {
            this.packets.add(packet);
        }
    }

    /** The chunk's holder with one player who sees it. */
    private static final class WatchedHolder extends ChunkHolder {
        private final LevelChunk chunk;

        WatchedHolder(ServerLevel level, LevelChunk chunk, ServerPlayer watcher) {
            super(chunk.getPos(), 31, level, level.getChunkSource().getLightEngine(), (_, _, _, _) -> {
            }, (_, _) -> List.of(watcher));
            this.chunk = chunk;
        }

        @Override
        public LevelChunk getTickingChunk() {
            return this.chunk;
        }

        /** C2ME's no-tick view distance reads the full-chunk future instead. */
        @Override
        public CompletableFuture<ChunkResult<LevelChunk>> getFullChunkFuture() {
            return CompletableFuture.completedFuture(ChunkResult.of(this.chunk));
        }
    }

    private final ServerLevel level;
    private final LevelChunk chunk;
    private final ServerPlayer player;
    private final PacketLog connection;
    private final WatchedHolder holder;

    /** Of the player's last action. */
    private int sequence;

    BlockPacketChecks(ServerLevel level) {
        this.level = level;
        this.chunk = level.getChunkAt(ORIGIN);
        GameProfile profile = new GameProfile(UUID.randomUUID(), "BlockChecks");
        this.player = new ServerPlayer(level.getServer(), level, profile, ClientInformation.createDefault());
        this.connection = new PacketLog(level.getServer(), this.player, profile);
        this.player.connection = this.connection;
        this.player.setPos(ORIGIN.getX() + 0.5, ORIGIN.getY(), ORIGIN.getZ() + 2.5);
        this.holder = new WatchedHolder(level, this.chunk, this.player);
    }

    void run() {
        check(this.holder.getTickingChunk() == this.chunk, "fixture ticking chunk missing");
        for (GameType mode : List.of(GameType.CREATIVE, GameType.SURVIVAL)) {
            this.player.setGameMode(mode);
            this.player.setOnGround(true);
            for (int count : new int[]{1, 2, 1}) {
                this.checkBroken(mode, count);
            }
        }
        System.out.println("BLOCK_PACKETS_PASSED");
    }

    private void checkBroken(GameType mode, int count) {
        List<BlockPos> changed = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            BlockPos target = ORIGIN.offset(i, 0, 0);
            this.level.setBlockAndUpdate(target, Blocks.DIRT.defaultBlockState());
            this.destroy(target, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK);
            if (mode == GameType.SURVIVAL) {
                for (int tick = 0; tick < BREAKING_TICKS; tick++) {
                    this.player.gameMode.tick();
                }
                this.destroy(target, ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK);
            }
            check(this.level.getBlockState(target).isAir(), mode + " server did not break block " + target);
            this.holder.blockChanged(target);
            check(this.holder.hasChangesToBroadcast(), "block update was not queued");
            changed.add(target);
        }

        this.connection.packets.clear();
        this.holder.broadcastChanges(this.chunk);
        List<BlockPos> sent = new ArrayList<>();
        for (Packet<?> packet : this.connection.packets) {
            for (BlockUpdate update : BlockUpdate.of(packet)) {
                check(update.state().isAir(), "wrong block state in " + packet.getClass().getSimpleName() + ": "
                        + update);
                sent.add(update.pos());
            }
        }
        check(sent.size() == changed.size() && sent.containsAll(changed),
                mode + " missing block updates: expected=" + changed + " actual=" + sent);
    }

    private void destroy(BlockPos target, ServerboundPlayerActionPacket.Action action) {
        this.player.gameMode.handleBlockBreakAction(target, action, Direction.UP, this.level.getMaxY(),
                ++this.sequence);
    }
}
