package com.synsenetwork.vanadium.travel;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelData;
import org.jspecify.annotations.Nullable;

/**
 * All settings that decide where vanilla respawns a player.
 *
 * @param config          the player's own respawn point, or null without one
 * @param spawnPointLevel the level of that, or null if there is none
 * @param gameType        the world's, as vanilla doesn't look for a place in an adventure map
 */
record RespawnDestination(ServerPlayer.@Nullable RespawnConfig config, @Nullable ServerLevel spawnPointLevel,
                          LevelData.RespawnData worldSpawn, ServerLevel worldSpawnLevel, GameType gameType) {
    static RespawnDestination of(MinecraftServer server, ServerPlayer player) {
        ServerPlayer.RespawnConfig config = player.getRespawnConfig();
        ServerLevel level = config == null ? null : server.getLevel(config.respawnData().dimension());
        return new RespawnDestination(config, level, server.getRespawnData(), server.findRespawnDimension(),
                server.getWorldData().getGameType());
    }
}
