package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.io.AsyncPlayerIo
import com.synsenetwork.vanadium.live.TestPlayer
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.network.config.PrepareSpawnTask
import net.minecraft.server.players.NameAndId
import net.minecraft.stats.Stats
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.phys.Vec3

/**
 * Live checks for `asyncPlayerIo`: async save, read-after-write consistency, and `PrepareSpawnTask` off-thread preload and
 * close eviction.
 */
internal object AsyncPlayerIoChecks {
    fun schedule(level: ServerLevel, ticked: TickedChecks) {
        val server = level.server
        val previousPlayerIo = Vanadium.config().asyncPlayerIo
        var testPlayer: TestPlayer? = null
        var playerUuid: UUID? = null
        var playerNameAndId: NameAndId? = null
        var prepareTask: PrepareSpawnTask? = null
        var prepareReady = false

        ticked.then("async player IO: join player and save asynchronously") {
            Vanadium.config().asyncPlayerIo = true
            check(AsyncPlayerIo.isEnabled()) { "AsyncPlayerIo should be enabled when asyncPlayerIo = true" }
            val floor = BlockPos(100, 99, 100)
            for (dx in -2..2) for (dz in -2..2) {
                level.setBlockAndUpdate(floor.offset(dx, 0, dz), Blocks.STONE.defaultBlockState())
            }
            val joined = TestPlayer(level, "AsyncIoTester", Vec3(100.5, 100.0, 100.5))
            joined.player.awardStat(Stats.JUMP, 7)
            testPlayer = joined
            playerUuid = joined.player.uuid
            playerNameAndId = NameAndId(joined.player.gameProfile)
            // Disconnect triggers PlayerList.remove -> PlayerList.save (player .dat, stats, advancements).
            joined.close()
            testPlayer = null

            // Immediate read must await the pending async save and return the saved player data.
            val loaded = server.playerList.loadPlayerData(checkNotNull(playerNameAndId))
            check(loaded.isPresent) { "loadPlayerData after async save returned empty" }
            AsyncPlayerIo.drainPendingWrites()
            val statsFile = server.getWorldPath(LevelResource.PLAYER_STATS_DIR).resolve("${playerUuid}.json")
            val advFile = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve("${playerUuid}.json")
            check(Files.isRegularFile(statsFile)) { "async stats file was not written: $statsFile" }
            check(Files.isRegularFile(advFile)) { "async advancements file was not written: $advFile" }
            check(Files.readString(statsFile).contains("jump")) { "saved stats missing expected jump stat" }
        }

        ticked.then("async player IO: start PrepareSpawnTask preload") {
            val task = PrepareSpawnTask(server, checkNotNull(playerNameAndId))
            task.start {}
            prepareTask = task
        }

        ticked.awaitAsync("async player IO: PrepareSpawnTask reaches Ready", 120) {
            val task = checkNotNull(prepareTask)
            prepareReady = task.tick()
            prepareReady
        }

        ticked.then("async player IO: verify preload cache populated and evicted on close") {
            val uuid = checkNotNull(playerUuid)
            check(prepareReady) { "PrepareSpawnTask did not become ready" }
            val preloaded = AsyncPlayerIo.getPreloadedPlayerData(uuid)
            check(preloaded != null && preloaded.isPresent) { "PrepareSpawnTask should have preloaded player .dat off-thread" }
            checkNotNull(prepareTask).close()
            prepareTask = null
            check(AsyncPlayerIo.getPreloadedPlayerData(uuid) == null) { "PrepareSpawnTask.close did not evict preloaded data" }
            // Another login of the account ends while this one is being prepared: what was read ahead is out of date.
            AsyncPlayerIo.preloadPlayer(server, checkNotNull(playerNameAndId), AtomicBoolean()).get(10, TimeUnit.SECONDS)
            val stale = checkNotNull(AsyncPlayerIo.getPreloadedPlayerData(uuid)) { "nothing was read ahead" }
            AsyncPlayerIo.savePlayerData(server.getWorldPath(LevelResource.PLAYER_DATA_DIR), uuid, stale.get())
            check(AsyncPlayerIo.getPreloadedPlayerData(uuid) == null) { "a save left the player's old data behind" }
            Vanadium.config().asyncPlayerIo = previousPlayerIo
            println("ASYNC_PLAYER_IO_CHECKS_PASSED")
        }
    }
}
