package com.synsenetwork.vanadium.integration

import com.google.common.collect.ImmutableList
import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.spawning.SpawnCounts
import com.synsenetwork.vanadium.spawning.SpawnPreparation
import java.util.UUID
import kotlin.random.Random
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.MobCategory
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.entity.monster.zombie.Zombie
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.LocalMobCapCalculator
import net.minecraft.world.level.NaturalSpawner
import net.minecraft.world.level.PotentialCalculator
import net.minecraft.world.level.entity.EntityLookup

internal object SpawnChecks {
    fun run(level: ServerLevel) {
        val map = level.chunkSource.chunkMap
        val chunk = level.getChunkAt(BlockPos(0, 100, 0))
        val entities = List<Entity>(2048) { i ->
            val mob = if (i % 2 == 0) Pig(EntityTypes.PIG, level) else Zombie(EntityTypes.ZOMBIE, level)
            mob.setPos((i % 16).toDouble(), 100.0, (i / 16 % 16).toDouble())
            if (i % 3 == 0) mob.setPersistenceRequired()
            mob
        }
        val chunks = NaturalSpawner.ChunkGetter { _, consumer -> consumer.accept(chunk) }
        fun caps() = LocalMobCapCalculator(map)
        check(level.allEntities is Collection<*>, "world entity view does not expose its size")
        for (size in intArrayOf(0, 256, 1023, 1024, 1025, 2048)) {
            val input = entities.subList(0, size)
            val expected = SpawnPreparation.createState(289, level, input, chunks, caps())
            val counted = SpawnPreparation.count(VanadiumServer.instance()!!.scheduler(), 289, level, input, chunks, caps(), ::caps)
            check(expected.mobCategoryCounts == counted.mobCategoryCounts, "sized count differs at $size")
            check(counted.mobCategoryCounts.values.sum() == input.count { !(it as net.minecraft.world.entity.Mob).isPersistenceRequired },
                "slice was not used at $size")
            var iterated = false
            val singlePass = Iterable {
                check(!iterated, "unsized input iterated twice")
                iterated = true
                input.iterator()
            }
            val unsized = SpawnPreparation.count(VanadiumServer.instance()!!.scheduler(), 289, level, singlePass, chunks, caps(), ::caps)
            check(expected.mobCategoryCounts == unsized.mobCategoryCounts, "unsized count differs at $size")
        }
        val lookup = EntityLookup<Entity>()
        val view = lookup.allEntities as Collection<*>
        check(view.isEmpty(), "new entity view is not empty")
        lookup.add(entities.first())
        check(view.size == 1 && entities.first() in view, "entity view lost live membership")
        expectUnsupported("entity view permits clearing") { (view as MutableCollection<*>).clear() }
        val iterator = view.iterator() as MutableIterator<*>
        iterator.next()
        expectUnsupported("entity view permits iterator removal") { iterator.remove() }
        lookup.remove(entities.first())
        check(view.isEmpty(), "entity view retained a removed entity")

        val worldReference = NaturalSpawner.createState(289, level, chunks, caps())
        val sharedCaps = caps()
        val worldCounted = SpawnPreparation.count(VanadiumServer.instance()!!.scheduler(), 289, level, chunks, sharedCaps, map)
        check(worldReference.mobCategoryCounts == worldCounted.mobCategoryCounts, "world/C2ME filter changed counts")
        check(worldCounted.localMobCapCalculator.playersNearChunk === sharedCaps.playersNearChunk,
            "parallel spawn count did not share playersNearChunk cache")

        val reference = SpawnPreparation.createState(289, level, entities, chunks, caps())
        val parallel = SpawnPreparation.count(VanadiumServer.instance()!!.scheduler(), 289, level, entities, chunks, caps(), ::caps)
        check(reference.mobCategoryCounts == parallel.mobCategoryCounts, "parallel spawn counts differ")
        check(reference.spawnableChunkCount == parallel.spawnableChunkCount, "spawnable chunk count changed")
        check(reference.spawnPotential.getPotentialEnergyChange(BlockPos(0, 100, 0), 1.0) ==
                parallel.spawnPotential.getPotentialEnergyChange(BlockPos(0, 100, 0), 1.0), "spawn density changed")
        // The stage's fallback, on a count state of its own: the level's keeps its skipped-count bookkeeping.
        val previous = Vanadium.config().parallelSpawning
        try {
            Vanadium.config().parallelSpawning = false
            val serial = SpawnCounts(level, map, VanadiumServer.instance()!!.scheduler()).prepare(289, chunks, caps())
            check(worldReference.mobCategoryCounts == serial.mobCategoryCounts, "spawn fallback changed counts")
        } finally {
            Vanadium.config().parallelSpawning = previous
        }

        val player = ServerPlayer(level.server, level.server.overworld(), GameProfile(UUID.randomUUID(), "SpawnCaps"),
            ClientInformation.createDefault())
        val combined = SpawnPreparation.createState(289, level, listOf(), chunks, caps())
        val density = PotentialCalculator()
        for (i in 0 until 4) {
            val partCaps = caps()
            partCaps.playersNearChunk.put(ChunkPos.pack(0, 0), listOf(player))
            repeat(20) { partCaps.addMob(ChunkPos(0, 0), MobCategory.MONSTER) }
            val part = SpawnPreparation.createState(289, level, listOf(), chunks, partCaps)
            part.mobCategoryCounts.put(MobCategory.MONSTER, 20)
            val pos = BlockPos(i + 1, 100, 0)
            part.spawnPotential.addCharge(pos, i + 0.25)
            density.addCharge(pos, i + 0.25)
            SpawnPreparation.merge(combined, part)
        }
        check(combined.mobCategoryCounts.getInt(MobCategory.MONSTER) == 80, "reduction lost category counts")
        check(!combined.localMobCapCalculator.canSpawn(MobCategory.MONSTER, ChunkPos(0, 0)), "reduction lost local player caps")
        check(combined.spawnPotential.getPotentialEnergyChange(BlockPos.ZERO, 1.0) ==
                density.getPotentialEnergyChange(BlockPos.ZERO, 1.0), "reduction changed charge values/order")
        val localCapAllowed = checkLocalCapParity(level)
        println("SPAWN_PREPARATION_CHECKS_PASSED entities=2048 counts=${parallel.mobCategoryCounts} localCapAllowed=$localCapAllowed")
    }

    /**
     * `LocalMobCapCalculator.canSpawn` against vanilla's method ([withVanillaPaths]) for chunks near no, one or
     * several players, each player below, at or above its cap in every category, or without counts.
     */
    private fun checkLocalCapParity(level: ServerLevel): Int {
        val players = List(4) {
            ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), "LocalCap$it"), ClientInformation.createDefault())
        }
        val random = Random(2635)
        var allowed = 0
        var cases = 0
        repeat(20) {
            val caps = LocalMobCapCalculator(level.chunkSource.chunkMap)
            // The last player never gets counts: vanilla lets it spawn every category.
            for ((index, player) in players.dropLast(1).withIndex()) {
                val own = ChunkPos(100 + index, 0)
                caps.playersNearChunk.put(own.pack(), ImmutableList.of(player))
                for (category in MobCategory.entries) {
                    val cap = category.maxInstancesPerChunk
                    val from = maxOf(0, cap - 1)
                    repeat(random.nextInt(from, maxOf(from + 1, cap + 2))) { caps.addMob(own, category) }
                }
            }
            for (chunk in 0 until 16) {
                val near = players.filter { random.nextInt(3) == 0 }.shuffled(random)
                caps.playersNearChunk.put(ChunkPos.pack(chunk, 0), if (near.isEmpty()) listOf() else ImmutableList.copyOf(near))
                for (category in MobCategory.entries) {
                    val pos = ChunkPos(chunk, 0)
                    val expected = withVanillaPaths { caps.canSpawn(category, pos) }
                    check(caps.canSpawn(category, pos) == expected) {
                        "canSpawn($category) near players ${near.map { players.indexOf(it) }} was ${!expected}, vanilla $expected"
                    }
                    cases++
                    if (expected) allowed++
                }
            }
        }
        check(allowed in 1 until cases, "local cap fixtures need both outcomes: $allowed of $cases")
        return allowed
    }

    private fun expectUnsupported(message: String, action: () -> Unit) {
        try {
            action()
        } catch (_: UnsupportedOperationException) {
            return // The read-only contract holds.
        }
        throw AssertionError(message)
    }
}
