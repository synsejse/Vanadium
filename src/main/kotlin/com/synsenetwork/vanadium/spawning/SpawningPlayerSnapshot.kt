package com.synsenetwork.vanadium.spawning

import net.minecraft.server.level.ChunkMap
import net.minecraft.server.level.ServerPlayer

/**
 * Immutable snapshot of non-spectator players and their positions for one tick's natural-spawn count and spawning
 * wave. Players do not move or join/leave between `NaturalSpawner.createState` and the end of `Stage.SPAWNING`,
 * so `LocalMobCapCalculator` can test `euclideanDistanceSquared < 16384.0` directly against dense arrays instead
 * of building a per-tick `ConcurrentLongObjectMap<List<ServerPlayer>>` and `ImmutableList` per chunk.
 *
 * [capture] returns null above [MAX_PLAYERS]: every lookup tests every player, so with many players the per-chunk
 * cache (one list per chunk, built once) is cheaper. The limit is not measured; the mixed bench has 8 players.
 */
class SpawningPlayerSnapshot(
    @JvmField val players: Array<ServerPlayer>,
    @JvmField val xs: DoubleArray,
    @JvmField val zs: DoubleArray,
    @JvmField val count: Int,
) {
    companion object {
        const val MAX_PLAYERS = 64
        const val SPAWN_DISTANCE_SQR = 16384.0

        @JvmField
        val EMPTY = SpawningPlayerSnapshot(emptyArray(), DoubleArray(0), DoubleArray(0), 0)

        @JvmStatic
        fun capture(chunkMap: ChunkMap): SpawningPlayerSnapshot? {
            val all = chunkMap.playerMap.allPlayers
            if (all.isEmpty()) return EMPTY
            if (all.size > MAX_PLAYERS) return null
            var count = 0
            val players = arrayOfNulls<ServerPlayer>(all.size)
            val xs = DoubleArray(all.size)
            val zs = DoubleArray(all.size)
            for (player in all) {
                if (player.isSpectator) continue
                val pos = player.position()
                players[count] = player
                xs[count] = pos.x
                zs[count] = pos.z
                count++
            }
            if (count == 0) return EMPTY
            @Suppress("UNCHECKED_CAST")
            val packed = (if (count == players.size) players else players.copyOf(count)) as Array<ServerPlayer>
            return SpawningPlayerSnapshot(
                packed,
                if (count == xs.size) xs else xs.copyOf(count),
                if (count == zs.size) zs else zs.copyOf(count),
                count,
            )
        }
    }
}
