package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.chunk.AsyncPortal
import com.synsenetwork.vanadium.io.AsyncPlayerIo
import com.synsenetwork.vanadium.live.TestPlayer
import java.nio.file.Files
import java.util.UUID
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.network.config.PrepareSpawnTask
import net.minecraft.server.players.NameAndId
import net.minecraft.stats.Stats
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.NetherPortalBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

/**
 * Live checks for experimental `asyncPlayerIo` (async save, read-after-write consistency, and
 * `PrepareSpawnTask` off-thread preload + close eviction) and `asyncPortals` (async Nether portal
 * search/teleport and cancellation when leaving the portal).
 */
internal object AsyncPlayerIoAndPortalChecks {
    private const val PORTAL_CHUNK_X = 12
    private const val PORTAL_CHUNK_Z = 12
    private val PORTAL_BASE = BlockPos(PORTAL_CHUNK_X * 16 + 6, 10, PORTAL_CHUNK_Z * 16 + 6)
    private const val CANCEL_CHUNK_X = 120
    private const val CANCEL_CHUNK_Z = 120
    private val CANCEL_PORTAL_BASE = BlockPos(CANCEL_CHUNK_X * 16 + 6, 10, CANCEL_CHUNK_Z * 16 + 6)

    fun schedule(level: ServerLevel, ticked: TickedChecks) {
        val server = level.server
        val nether = checkNotNull(server.getLevel(Level.NETHER)) { "missing nether level" }
        val previousPlayerIo = Vanadium.config.asyncPlayerIo
        var testPlayer: TestPlayer? = null
        var playerUuid: UUID? = null
        var playerNameAndId: NameAndId? = null
        var prepareTask: PrepareSpawnTask? = null
        var prepareReady = false
        val savedPortalBlocks = ArrayList<Pair<BlockPos, BlockState>>()
        var portalPig: Pig? = null
        var portalPigUuid: UUID? = null
        var cancelPig: Pig? = null
        var cancelSteppedOut = false
        var cancelWaitTicks = 0
        var completedBefore = 0L
        var cancelledBefore = 0L

        // --- 1. Experimental Async Player I/O (save + read-after-write + PrepareSpawnTask preload) ---
        ticked.then("async player IO: join player and save asynchronously") {
            Vanadium.config.asyncPlayerIo = true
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
            Vanadium.config.asyncPlayerIo = previousPlayerIo
            println("ASYNC_PLAYER_IO_CHECKS_PASSED")
        }

        // --- 2. Async Nether Portal Search & Teleport ---
        ticked.then("async portals: force portal chunks and build frames") {
            check(AsyncPortal.isEnabled()) { "AsyncPortal should be enabled during integration checks" }
            level.resetEmptyTime()
            level.setChunkForced(PORTAL_CHUNK_X, PORTAL_CHUNK_Z, true)
            level.setChunkForced(CANCEL_CHUNK_X, CANCEL_CHUNK_Z, true)
            level.getChunk(PORTAL_CHUNK_X, PORTAL_CHUNK_Z)
            level.getChunk(CANCEL_CHUNK_X, CANCEL_CHUNK_Z)
        }

        ticked.awaitAsync("async portals: portal chunks entity-ticking", 100) {
            level.isPositionEntityTicking(PORTAL_BASE) && level.isPositionEntityTicking(CANCEL_PORTAL_BASE)
        }

        ticked.then("async portals: spawn entity in portal") {
            completedBefore = AsyncPortal.completedCount()
            cancelledBefore = AsyncPortal.cancelledCount()
            buildPortalFrame(level, PORTAL_BASE, savedPortalBlocks)
            val pig = checkNotNull(EntityTypes.PIG.create(level, EntitySpawnReason.COMMAND))
            pig.setPos(PORTAL_BASE.x + 1.5, PORTAL_BASE.y + 1.0, PORTAL_BASE.z + 0.5)
            pig.setPersistenceRequired()
            check(level.addFreshEntity(pig)) { "failed to add portal pig" }
            portalPig = pig
            portalPigUuid = pig.uuid
        }

        ticked.awaitAsync("async portals: pig teleports to Nether asynchronously", 150) {
            val orig = checkNotNull(portalPig)
            val uuid = checkNotNull(portalPigUuid)
            if (orig.isAlive) return@awaitAsync false
            val arrived = nether.getEntity(uuid)
            arrived != null && arrived.isAlive
        }

        // --- 3. Async Nether Portal Cancellation on Leave ---
        ticked.then("async portals: spawn entity in distant portal to test cancel on leave") {
            buildPortalFrame(level, CANCEL_PORTAL_BASE, savedPortalBlocks)
            val pig = checkNotNull(EntityTypes.PIG.create(level, EntitySpawnReason.COMMAND))
            pig.setPos(CANCEL_PORTAL_BASE.x + 1.5, CANCEL_PORTAL_BASE.y + 1.0, CANCEL_PORTAL_BASE.z + 0.5)
            pig.setPersistenceRequired()
            check(level.addFreshEntity(pig)) { "failed to add cancel-test pig" }
            cancelPig = pig
        }

        ticked.until("async portals: move entity out of portal as soon as search starts") {
            val pig = checkNotNull(cancelPig)
            // First tick in portal sets portalProcess; next tick starts the async search. Move out right away.
            if (!cancelSteppedOut && pig.portalProcess != null) {
                pig.setPos(CANCEL_PORTAL_BASE.x + 1.5, CANCEL_PORTAL_BASE.y + 1.0, CANCEL_PORTAL_BASE.z + 4.5)
                cancelSteppedOut = true
                return@until false
            }
            if (!cancelSteppedOut) return@until false
            // Stay outside for 15 ticks and confirm the cancelled search does not teleport the entity.
            check(pig.isAlive && pig.level() === level) { "entity teleported despite leaving portal" }
            ++cancelWaitTicks >= 15
        }

        ticked.then("async portals: cleanup") {
            check(AsyncPortal.completedCount() > completedBefore) {
                "expected at least one completed async portal search (before=$completedBefore after=${AsyncPortal.completedCount()})"
            }
            check(AsyncPortal.cancelledCount() > cancelledBefore) {
                "expected at least one cancelled async portal search (before=$cancelledBefore after=${AsyncPortal.cancelledCount()})"
            }
            portalPigUuid?.let { nether.getEntity(it)?.remove(Entity.RemovalReason.DISCARDED) }
            portalPig?.remove(Entity.RemovalReason.DISCARDED)
            cancelPig?.remove(Entity.RemovalReason.DISCARDED)
            for ((pos, state) in savedPortalBlocks) level.setBlockAndUpdate(pos, state)
            savedPortalBlocks.clear()
            level.setChunkForced(PORTAL_CHUNK_X, PORTAL_CHUNK_Z, false)
            level.setChunkForced(CANCEL_CHUNK_X, CANCEL_CHUNK_Z, false)
            println("ASYNC_PORTAL_CHECKS_PASSED")
        }
    }

    private fun buildPortalFrame(level: ServerLevel, base: BlockPos, saved: MutableList<Pair<BlockPos, BlockState>>) {
        val portalState = Blocks.NETHER_PORTAL.defaultBlockState().setValue(NetherPortalBlock.AXIS, Direction.Axis.X)
        // Place obsidian frame first so neighbor updates do not shatter incomplete portal blocks.
        for (dx in 0..3) for (dy in 0..4) {
            val frame = dx == 0 || dx == 3 || dy == 0 || dy == 4
            if (!frame) continue
            val p = base.offset(dx, dy, 0)
            saved.add(p to level.getBlockState(p))
            level.setBlockAndUpdate(p, Blocks.OBSIDIAN.defaultBlockState())
        }
        for (dx in 1..2) for (dy in 1..3) {
            val p = base.offset(dx, dy, 0)
            saved.add(p to level.getBlockState(p))
            level.setBlock(p, portalState, 2)
        }
        // Stone floor beside the portal for the cancel-on-leave step-out position.
        for (dx in 0..3) for (dz in 1..5) {
            val p = base.offset(dx, 0, dz)
            saved.add(p to level.getBlockState(p))
            level.setBlockAndUpdate(p, Blocks.STONE.defaultBlockState())
        }
    }
}
