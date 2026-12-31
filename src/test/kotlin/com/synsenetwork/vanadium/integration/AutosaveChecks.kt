package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.live.TestPlayer
import java.util.concurrent.CompletableFuture
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.level.chunk.storage.EntityStorage
import net.minecraft.world.level.entity.ChunkEntities
import net.minecraft.world.level.entity.PersistentEntitySectionManager
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.level.storage.ValueOutput
import net.minecraft.world.phys.Vec3

/** An autosave saves nothing in the tick it is due in and everything in the ticks after, unless saving is turned off. */
internal class AutosaveChecks private constructor(private val level: ServerLevel) {
    /** Another thread writes the file, so that does not show when they were saved. */
    private class Player(server: MinecraftServer, level: ServerLevel, profile: GameProfile, information: ClientInformation) :
        ServerPlayer(server, level, profile, information) {
        var saves = 0

        override fun addAdditionalSaveData(output: ValueOutput) {
            saves++
            super.addAdditionalSaveData(output)
        }
    }

    private lateinit var client: TestPlayer
    private lateinit var pig: Pig
    private lateinit var loaded: CompletableFuture<out ChunkEntities<*>>

    private fun schedule(checks: TickedChecks) {
        checks.then("autosave: a player and a pig") {
            val position = Vec3.atBottomCenterOf(level.respawnData.pos().atY(200))
            client = TestPlayer(level, "Saved", position, create = ::Player)
            pig = Pig(EntityTypes.PIG, level).apply {
                setPersistenceRequired()
                isNoAi = true
                isNoGravity = true
                setPos(position)
            }
            check(level.addFreshEntity(pig), "the pig was not added")
        }
        checks.then("autosave: saving is turned off halfway") {
            pig.customName = Component.literal("unsaved")
            autosave()
            level.noSave = true
        }
        scheduleRead(checks)
        checks.then("autosave: the rest was not saved") {
            check(savedName() != "unsaved", "the pig was saved in spite of /save-off")
            level.noSave = false
        }
        checks.then("autosave: the next one") {
            client.player.totalExperience = EXPERIENCE
            pig.customName = Component.literal("saved")
            val player = client.player as Player
            val saves = player.saves
            autosave()
            check(player.saves == saves, "the player was saved at once")
        }
        scheduleRead(checks)
        checks.then("autosave: all of it was saved") {
            check(savedExperience() == EXPERIENCE) { "the player was saved with ${savedExperience()} experience" }
            check(savedName() == "saved") { "the pig was saved as ${savedName()}" }
        }
        checks.then("autosave: a changed chunk") {
            val chunk = level.getChunkAt(pig.blockPosition())
            chunk.markUnsaved()
            autosave()
            check(chunk.isUnsaved, "the chunk was saved at once")
            // Here and now: between ticks, changed chunks are saved without an autosave as well.
            while (!VanadiumServer.instance()!!.spareTime().isEmpty()) VanadiumServer.instance()!!.spareTime().use(Long.MAX_VALUE)
            check(!chunk.isUnsaved, "the autosave left out a changed chunk")
            pig.discard()
            client.close()
            println("AUTOSAVE_CHECKS_PASSED")
        }
    }

    private fun autosave() {
        AUTOSAVE.invoke(level.server)
        check(!VanadiumServer.instance()!!.spareTime().isEmpty(), "the autosave left nothing for later")
    }

    private fun scheduleRead(checks: TickedChecks) {
        checks.awaitAsync("autosave: it ends", 100) { VanadiumServer.instance()!!.spareTime().isEmpty() }
        checks.then("autosave: the pig's chunk is read") {
            val manager = ServerLevel::class.java.getDeclaredField("entityManager").apply { isAccessible = true }.get(level)
            val storage = PersistentEntitySectionManager::class.java.getDeclaredField("permanentStorage").apply { isAccessible = true }
            loaded = (storage.get(manager) as EntityStorage).loadEntities(pig.chunkPosition())
        }
        checks.awaitAsync("autosave: the pig's chunk has been read", 100) { loaded.isDone }
    }

    private fun savedName(): String? =
        loaded.join().entities.toList().filterIsInstance<Pig>().singleOrNull { it.uuid == pig.uuid }?.customName?.string

    private fun savedExperience(): Int? {
        val file = level.server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve("${client.player.uuid}.dat")
        return if (file.toFile().exists()) NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()).getIntOr("XpTotal", 0) else null
    }

    companion object {
        private const val EXPERIENCE = 4321
        private val AUTOSAVE = MinecraftServer::class.java.getDeclaredMethod("autoSave").apply { isAccessible = true }

        fun schedule(level: ServerLevel, checks: TickedChecks) = AutosaveChecks(level).schedule(checks)
    }
}
