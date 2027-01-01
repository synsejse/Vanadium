package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.integration.Races.Companion.AREA
import com.synsenetwork.vanadium.integration.Races.Companion.ORIGIN
import com.synsenetwork.vanadium.integration.Races.Companion.RACERS
import com.synsenetwork.vanadium.integration.Races.Companion.busy
import net.minecraft.core.BlockPos
import net.minecraft.core.GlobalPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.ai.behavior.BehaviorControl
import net.minecraft.world.entity.ai.behavior.YieldJobSite
import net.minecraft.world.entity.ai.goal.FollowFlockLeaderGoal
import net.minecraft.world.entity.ai.gossip.GossipType
import net.minecraft.world.entity.ai.memory.MemoryModuleType
import net.minecraft.world.entity.ai.village.ReputationEventType
import net.minecraft.world.entity.ai.village.poi.PoiManager
import net.minecraft.world.entity.animal.equine.Llama
import net.minecraft.world.entity.animal.fish.AbstractSchoolingFish
import net.minecraft.world.entity.animal.golem.IronGolem
import net.minecraft.world.entity.npc.villager.Villager
import net.minecraft.world.entity.npc.villager.VillagerProfession
import net.minecraft.world.level.block.Blocks

/** Mobs that live together agree in the same instant: who gets a workstation, who leads, who asks for a golem ([Races]). */
internal object MobRaceChecks {
    fun run(level: ServerLevel) {
        Races.run(level) {
            race("jobSites") { jobSites() }
            race("jobSiteGiverKilled") { jobSiteGiverKilled() }
            race("witnesses") { witnesses() }
            race("fishSchools") { fishSchools() }
            race("llamas") { llamas() }
            // Below what a round clears. A golem comes up to eight blocks away.
            val ground = BlockPos.betweenClosed(ORIGIN.offset(-8, -3, -8), ORIGIN.offset(7, -3, 7)).map(BlockPos::immutable)
            for (pos in ground) level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2)
            race("golems") { golems() }
            for (pos in ground) level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2)
        }
        println("MOB_RACE_CHECKS_PASSED")
    }

    /**
     * Three villagers offer the workstation each walks to to one librarian who has none. The librarian gets one, and the others
     * keep theirs: a workstation that nobody remembers stays taken.
     */
    private fun Races.jobSites(): Boolean {
        val sites = listOf(ORIGIN.north(2), ORIGIN.east(2), ORIGIN.west(2))
        val librarian = librarian(sites)
        val villagers = racers(EntityTypes.VILLAGER, RACERS - 1)
        val offers = villagers.zip(sites) { villager, site -> villager to offer(villager, site, librarian) }.toMap()
        together(villagers + librarian) { offers[it]?.tryStart(level, it, level.gameTime) }
        val remembered = (villagers + librarian).mapNotNull { it.brain.getMemory(MemoryModuleType.POTENTIAL_JOB_SITE).orElse(null)?.pos }
        return librarian.brain.hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE) && remembered.sorted() == sites.sorted()
    }

    /**
     * A villager is killed while it hands its workstation to a librarian who is still ticking. The dead give theirs back, so either
     * the librarian has it, or it is free.
     */
    private fun Races.jobSiteGiverKilled(): Boolean {
        val site = ORIGIN.north(2)
        val librarian = librarian(listOf(site))
        val giver = create(EntityTypes.VILLAGER)
        val offer = offer(giver, site, librarian)
        check(level.poiManager.take({ true }, { _, pos -> pos == site }, site, 1).isPresent) { "the workstation is not free" }
        val pigs = racers(EntityTypes.PIG, RACERS - 2)
        together(pigs + giver + librarian) {
            when (it) {
                giver -> offer.tryStart(level, giver, level.gameTime)
                librarian -> busy()
                else -> giver.hurtServer(level, level.damageSources().mobAttack(it), 100f)
            }
        }
        val free = level.poiManager.getInRange({ true }, site, 1, PoiManager.Occupancy.HAS_SPACE).findAny().isPresent
        return giver.isDeadOrDying && free != librarian.brain.hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE)
    }

    /** A librarian without a workstation, who can walk to those at [sites]. */
    private fun Races.librarian(sites: List<BlockPos>): Villager {
        for (pos in BlockPos.betweenClosed(ORIGIN.offset(-3, -1, -3), ORIGIN.offset(3, -1, 3))) level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2)
        for (site in sites) level.setBlock(site, Blocks.LECTERN.defaultBlockState(), 2)
        val librarian = create(EntityTypes.VILLAGER)
        librarian.villagerData = librarian.villagerData.withProfession(level.registryAccess(), VillagerProfession.LIBRARIAN)
        // Only who stands on something finds a path.
        librarian.setOnGround(true)
        return librarian
    }

    private fun Races.offer(giver: Villager, site: BlockPos, receiver: Villager): BehaviorControl<Villager> {
        giver.brain.setMemory(MemoryModuleType.POTENTIAL_JOB_SITE, GlobalPos.of(level.dimension(), site))
        giver.brain.setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, listOf(receiver))
        return YieldJobSite.create(0.5f)
    }

    /** A villager sees several murders in the same tick and remembers every murderer. */
    private fun Races.witnesses(): Boolean {
        val witness = create(EntityTypes.VILLAGER)
        val murderers = racers(EntityTypes.PIG)
        together(murderers) { level.onReputationEvent(ReputationEventType.VILLAGER_KILLED, it, witness) }
        return murderers.all { witness.gossips.gossipEntries[it.uuid]?.getInt(GossipType.MAJOR_NEGATIVE) == 25 }
    }

    /** Fish look for a school together, and then all leave. Whoever leads knows how many follow. */
    private fun Races.fishSchools(): Boolean {
        val fish = racers(EntityTypes.COD)
        for (one in fish) check(level.addFreshEntity(one)) { "$one was not added" }
        val goals = fish.associateWith { Races.goal(it, "FollowFlockLeaderGoal") }
        goals.values.forEach { NEXT_START_TICK.setInt(it, 0) }
        together(fish) { goals.getValue(it).canUse() }
        val joined = fish.any { it.isFollower } && schoolsAreCounted(fish)
        together(fish) { if (it.isFollower) goals.getValue(it).stop() }
        return joined && fish.none { it.isFollower } && schoolsAreCounted(fish)
    }

    private fun schoolsAreCounted(fish: List<AbstractSchoolingFish>) =
        fish.all { leader -> SCHOOL_SIZE.getInt(leader) == 1 + fish.count { LEADER.get(it) === leader } }

    /** Llamas reach the end of a caravan together: one follows its leader. */
    private fun Races.llamas(): Boolean {
        val leader = create(EntityTypes.LLAMA)
        leader.setPos(leader.x - 4, leader.y, leader.z)
        val holder = create(EntityTypes.PIG)
        check(level.addFreshEntity(leader) && level.addFreshEntity(holder)) { "the caravan was not added" }
        leader.setLeashedTo(holder, false)
        val llamas = racers(EntityTypes.LLAMA)
        val goals = llamas.associateWith { Races.goal(it, "LlamaFollowCaravanGoal") }
        together(llamas) { goals.getValue(it).canUse() }
        val follower = llamas.singleOrNull { it.caravanHead === leader }
        return follower != null && CARAVAN_TAIL.get(leader) === follower
    }

    /** Villagers all ask for a golem in the same tick: one comes, and everybody has heard of it. */
    private fun Races.golems(): Boolean {
        val villagers = racers(EntityTypes.VILLAGER)
        for (villager in villagers) {
            villager.brain.setMemory(MemoryModuleType.LAST_SLEPT, level.gameTime)
            check(level.addFreshEntity(villager)) { "$villager was not added" }
        }
        together(villagers) { it.spawnGolemIfNeeded(level, level.gameTime, 3) }
        val golems = level.getEntitiesOfClass(IronGolem::class.java, AREA.inflate(8.0))
        golems.forEach(IronGolem::discard)
        return golems.size == 1 && villagers.all { it.brain.hasMemoryValue(MemoryModuleType.GOLEM_DETECTED_RECENTLY) }
    }

    private val NEXT_START_TICK = FollowFlockLeaderGoal::class.java.getDeclaredField("nextStartTick").apply { isAccessible = true }
    private val SCHOOL_SIZE = AbstractSchoolingFish::class.java.getDeclaredField("schoolSize").apply { isAccessible = true }
    private val LEADER = AbstractSchoolingFish::class.java.getDeclaredField("leader").apply { isAccessible = true }
    private val CARAVAN_TAIL = Llama::class.java.getDeclaredField("caravanTail").apply { isAccessible = true }
}
