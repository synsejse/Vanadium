package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.integration.Races.Companion.AREA
import com.synsenetwork.vanadium.integration.Races.Companion.ORIGIN
import com.synsenetwork.vanadium.integration.Races.Companion.RACERS
import com.synsenetwork.vanadium.integration.Races.Companion.busy
import com.synsenetwork.vanadium.live.interactions
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Mth
import net.minecraft.util.Unit
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.ai.behavior.HarvestFarmland
import net.minecraft.world.entity.ai.behavior.TryLaySpawnOnFluidNearLand
import net.minecraft.world.entity.ai.goal.MoveToBlockGoal
import net.minecraft.world.entity.ai.memory.MemoryModuleType
import net.minecraft.world.entity.ai.memory.WalkTarget
import net.minecraft.world.entity.animal.Animal
import net.minecraft.world.entity.animal.turtle.Turtle
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.entity.monster.Enderman
import net.minecraft.world.entity.npc.villager.Villager
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.CropBlock
import net.minecraft.world.level.block.SweetBerryBushBlock
import net.minecraft.world.level.block.entity.BrushableBlockEntity
import net.minecraft.world.level.block.state.BlockState
import java.lang.reflect.Method

/** Entities that change one block in the same instant: what the block holds goes to one of them ([Races]). */
internal object BlockRaceChecks {
    fun run(level: ServerLevel) {
        Races.run(level) {
            race("destroyBlock") { destroyBlock() }
            race("endermanTake") { endermanTake(it) }
            race("endermanPlace") { endermanPlace(it) }
            race("endermanKilledTaking") { endermanKilledTaking(it) }
            race("endermanKilledPlacing") { endermanKilledPlacing(it) }
            race("foxBerries") { foxBerries() }
            race("fallingBlocks") { fallingBlocks() }
            race("villagerPlants") { villagerPlants() }
            race("silverfishMerge") { silverfishMerge() }
            race("witherRose") { witherRose() }
            race("leashKnot") { leashKnot() }
            race("rabbitCarrots") { rabbitCarrots() }
            race("beeCrops") { beeCrops() }
            race("turtleEggs") { turtleEggs() }
            race("frogSpawn") { frogSpawn() }
            race("snowTrail") { snowTrail() }
            race("brushing") { brushing() }
        }
        println("BLOCK_RACE_CHECKS_PASSED")
    }

    private fun Races.destroyBlock(): Boolean {
        level.setBlock(ORIGIN, Blocks.DIRT.defaultBlockState(), 2)
        together(racers(EntityTypes.PIG)) { level.destroyBlock(ORIGIN, true, it) }
        return dropped() == 1 && level.getBlockState(ORIGIN).isAir
    }

    private fun Races.endermanTake(round: Int): Boolean {
        val endermen = racers(EntityTypes.ENDERMAN)
        val target = seed(endermen, round, reach = 2.0, height = 3.0)
        level.setBlock(target, Blocks.DIRT.defaultBlockState(), 2)
        val goals = endermen.associateWith { Races.goal(it, "EndermanTakeBlockGoal") }
        together(endermen) { goals.getValue(it).tick() }
        return endermen.count { it.carriedBlock != null } == 1 && level.getBlockState(target).isAir
    }

    private fun Races.endermanPlace(round: Int): Boolean {
        val endermen = racers(EntityTypes.ENDERMAN)
        val target = seed(endermen, round, reach = 1.0, height = 2.0)
        level.setBlock(target.below(), Blocks.STONE.defaultBlockState(), 2)
        val carried = listOf(Blocks.DIRT, Blocks.SAND, Blocks.GRAVEL, Blocks.CLAY)
        endermen.forEachIndexed { i, enderman -> enderman.carriedBlock = carried[i].defaultBlockState() }
        val goals = endermen.associateWith { Races.goal(it, "EndermanLeaveBlockGoal") }
        together(endermen) { goals.getValue(it).tick() }
        return endermen.count { it.carriedBlock == null } == 1 && !level.getBlockState(target).isAir
    }

    private fun Races.endermanKilledTaking(round: Int): Boolean {
        val enderman = racers(EntityTypes.ENDERMAN).first()
        val target = seed(listOf(enderman), round, reach = 2.0, height = 3.0)
        level.setBlock(target, Blocks.DIRT.defaultBlockState(), 2)
        return killed(enderman, "EndermanTakeBlockGoal", target)
    }

    private fun Races.endermanKilledPlacing(round: Int): Boolean {
        val enderman = racers(EntityTypes.ENDERMAN).first()
        val target = seed(listOf(enderman), round, reach = 1.0, height = 2.0)
        level.setBlock(target.below(), Blocks.STONE.defaultBlockState(), 2)
        enderman.carriedBlock = Blocks.DIRT.defaultBlockState()
        return killed(enderman, "EndermanLeaveBlockGoal", target)
    }

    /** Kills [enderman] while it waits to take or place dirt at [target], because others change blocks, too. */
    private fun Races.killed(enderman: Enderman, goalName: String, target: BlockPos): Boolean {
        val goal = Races.goal(enderman, goalName)
        val pigs = racers(EntityTypes.PIG).drop(1)
        together(listOf(enderman) + pigs) { racer ->
            when (racer) {
                enderman -> goal.tick()
                pigs.first() -> enderman.hurtServer(level, level.damageSources().mobAttack(pigs.first()), 1000f)
                else -> level.setBlock(ORIGIN.offset(3, pigs.indexOf(racer), 3), Blocks.STONE.defaultBlockState(), 3)
            }
        }
        val left = if (level.getBlockState(target).`is`(Blocks.DIRT)) 1 else 0
        return enderman.isDeadOrDying && dropped(Items.DIRT) + left == 1
    }

    private fun Races.foxBerries(): Boolean {
        level.setBlock(ORIGIN, Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 3), 2)
        val foxes = racers(EntityTypes.FOX)
        foxes.forEach { it.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY) }
        val goals = foxes.associateWith { Races.goal(it, "FoxEatBerriesGoal") }
        goals.values.forEach { GOAL_POS.set(it, ORIGIN) }
        val pick = method(goals.values.first().javaClass, "onReachedTarget")
        together(foxes) { pick.invoke(goals.getValue(it)) }
        val berries = dropped() + foxes.sumOf { it.mainHandItem.count }
        return berries in 2..3 && level.getBlockState(ORIGIN).getValue(SweetBerryBushBlock.AGE) == 1
    }

    private fun Races.fallingBlocks(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.STONE.defaultBlockState(), 2)
        val create = FallingBlockEntity::class.java.getDeclaredConstructor(Level::class.java, Double::class.javaPrimitiveType,
            Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, BlockState::class.java).apply { isAccessible = true }
        val blocks = listOf(Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL, Blocks.DIRT)
            .map { create.newInstance(level, ORIGIN.x + 0.5, ORIGIN.y.toDouble(), ORIGIN.z + 0.5, it.defaultBlockState()) }
        together(blocks) { it.tick() }
        return dropped() == RACERS - 1 && !level.getBlockState(ORIGIN).isAir && blocks.all { it.isRemoved }
    }

    private fun Races.villagerPlants(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.FARMLAND.defaultBlockState(), 2)
        val villagers = racers(EntityTypes.VILLAGER)
        val seeds = listOf(Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO, Items.BEETROOT_SEEDS)
        villagers.forEachIndexed { i, villager -> villager.inventory.setItem(0, ItemStack(seeds[i], 4)) }
        val target = HarvestFarmland::class.java.getDeclaredField("aboveFarmlandPos").apply { isAccessible = true }
        val behaviors = villagers.associateWith { HarvestFarmland().also { behavior -> target.set(behavior, ORIGIN) } }
        val plant = HarvestFarmland::class.java.getDeclaredMethod("tick", ServerLevel::class.java, Villager::class.java,
            Long::class.javaPrimitiveType).apply { isAccessible = true }
        together(villagers) { plant.invoke(behaviors.getValue(it), level, it, 1L) }
        return villagers.sumOf { it.inventory.getItem(0).count } == 4 * RACERS - 1
    }

    private fun Races.silverfishMerge(): Boolean {
        val silverfish = racers(EntityTypes.SILVERFISH)
        level.setBlock(ORIGIN.north(), Blocks.STONE.defaultBlockState(), 2)
        val goals = silverfish.associateWith { Races.goal(it, "SilverfishMergeWithStoneGoal") }
        for (goal in goals.values) {
            goal.javaClass.getDeclaredField("doMerge").apply { isAccessible = true }.setBoolean(goal, true)
            goal.javaClass.getDeclaredField("selectedDirection").apply { isAccessible = true }.set(goal, Direction.NORTH)
        }
        together(silverfish) { goals.getValue(it).start() }
        return silverfish.count { it.isRemoved } == 1 && level.getBlockState(ORIGIN.north()).`is`(Blocks.INFESTED_STONE)
    }

    private fun Races.witherRose(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.DIRT.defaultBlockState(), 2)
        val wither = EntityTypes.WITHER.create(level, EntitySpawnReason.COMMAND)!!
        val bloom = LivingEntity::class.java.getDeclaredMethod("createWitherRose", LivingEntity::class.java).apply { isAccessible = true }
        together(racers(EntityTypes.PIG)) { bloom.invoke(it, wither) }
        return dropped() == RACERS - 1 && level.getBlockState(ORIGIN).`is`(Blocks.WITHER_ROSE)
    }

    private fun Races.leashKnot(): Boolean {
        level.setBlock(ORIGIN, Blocks.OAK_FENCE.defaultBlockState(), 2)
        together(racers(EntityTypes.PIG)) { LeashFenceKnotEntity.getOrCreateKnot(level, ORIGIN) }
        return level.getEntitiesOfClass(LeashFenceKnotEntity::class.java, AREA).size == 1
    }

    /** Rabbits eat from a carrot plant that somebody breaks: it does not come back. */
    private fun Races.rabbitCarrots(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.FARMLAND.defaultBlockState(), 2)
        level.setBlock(ORIGIN, Blocks.CARROTS.defaultBlockState().setValue(CropBlock.AGE, 7), 2)
        val rabbits: List<Mob> = racers(EntityTypes.RABBIT, RACERS - 1)
        val goals = rabbits.associateWith { Races.goal(it, "RaidGardenGoal") }
        for (goal in goals.values) {
            GOAL_POS.set(goal, ORIGIN.below())
            goal.javaClass.getDeclaredField("canRaid").apply { isAccessible = true }.setBoolean(goal, true)
        }
        val farmer = create(EntityTypes.PIG)
        together(rabbits + farmer) { if (it === farmer) level.destroyBlock(ORIGIN, true, it) else goals.getValue(it).tick() }
        return level.getBlockState(ORIGIN).isAir
    }

    /** Bees let a crop grow that somebody breaks. */
    private fun Races.beeCrops(): Boolean {
        val crop = ORIGIN.below()
        level.setBlock(crop.below(), Blocks.FARMLAND.defaultBlockState(), 2)
        level.setBlock(crop, Blocks.WHEAT.defaultBlockState(), 2)
        val bees: List<Mob> = racers(EntityTypes.BEE, RACERS - 1)
        val goals = bees.associateWith { Races.goal(it, "BeeGrowCropGoal") }
        val lucky = generateSequence(0L, Long::inc).first { seed ->
            bees.first().random.setSeed(seed)
            bees.first().random.nextInt(BEE_GROWS_ONCE_IN) == 0
        }
        bees.forEach { it.random.setSeed(lucky) }
        val farmer = create(EntityTypes.PIG)
        together(bees + farmer) { if (it === farmer) level.destroyBlock(crop, true, it) else goals.getValue(it).tick() }
        return level.getBlockState(crop).isAir
    }

    /** Turtles lay eggs where somebody puts a stone. The stone stays, and no turtle lays its eggs on another's. */
    private fun Races.turtleEggs(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.SAND.defaultBlockState(), 2)
        val turtles: List<Animal> = racers(EntityTypes.TURTLE, RACERS - 1)
        val goals = turtles.associateWith { Races.goal(it, "TurtleLayEggGoal") }
        goals.values.forEach { GOAL_POS.set(it, ORIGIN.below()) }
        turtles.forEach { LAY_EGG_COUNTER.setInt(it, 1_000) }
        val pig = create(EntityTypes.PIG)
        together(turtles + pig) { if (it === pig) putStone(ORIGIN) else goals.getValue(it).tick() }
        return level.getBlockState(ORIGIN).`is`(Blocks.STONE) && turtles.count { it.isInLove } <= 1
    }

    private fun Races.frogSpawn(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.STONE.defaultBlockState(), 2)
        level.setBlock(ORIGIN.below().north(), Blocks.WATER.defaultBlockState(), 2)
        val frogs: List<Mob> = racers(EntityTypes.FROG, RACERS - 1)
        for (frog in frogs) {
            frog.setOnGround(true)
            frog.brain.setMemory(MemoryModuleType.IS_PREGNANT, Unit.INSTANCE)
            frog.brain.setMemory(MemoryModuleType.WALK_TARGET, WalkTarget(ORIGIN, 1f, 0))
        }
        val layings = frogs.associateWith { TryLaySpawnOnFluidNearLand.create(Blocks.FROGSPAWN) }
        val pig = create(EntityTypes.PIG)
        together(frogs + pig) { if (it === pig) putStone(ORIGIN.north()) else layings.getValue(it).tryStart(level, it, level.gameTime) }
        return level.getBlockState(ORIGIN.north()).`is`(Blocks.STONE) &&
            frogs.count { !it.brain.hasMemoryValue(MemoryModuleType.IS_PREGNANT) } <= 1
    }

    private fun Races.snowTrail(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.STONE.defaultBlockState(), 2)
        val golems = racers(EntityTypes.SNOW_GOLEM, RACERS - 1)
        val pig = create(EntityTypes.PIG)
        together(golems + pig) { if (it === pig) putStone(ORIGIN) else it.aiStep() }
        return level.getBlockState(ORIGIN).`is`(Blocks.STONE)
    }

    /** The others wait for it as they would for an explosion. */
    private fun Races.putStone(pos: BlockPos) {
        check(interactions.enterShared(Interactions.Write.BLOCK)) { "not in a tick" }
        try {
            busy()
            level.setBlock(pos, Blocks.STONE.defaultBlockState(), 3)
        } finally {
            interactions.exit()
        }
    }

    /** Several brush the last grains away: what lay in the sand falls out once. */
    private fun Races.brushing(): Boolean {
        level.setBlock(ORIGIN, Blocks.SUSPICIOUS_SAND.defaultBlockState(), 2)
        val sand = level.getBlockEntity(ORIGIN) as BrushableBlockEntity
        BURIED.set(sand, ItemStack(Items.DIAMOND))
        BRUSH_COUNT.setInt(sand, 9)
        together(racers(EntityTypes.PIG)) { sand.brush(level.gameTime, level, it, Direction.UP, ItemStack(Items.BRUSH)) }
        return dropped(Items.DIAMOND) == 1 && level.getBlockState(ORIGIN).`is`(Blocks.SAND)
    }

    /** Gives all [endermen] the same random stream and returns the block their goal picks with it. */
    private fun seed(endermen: List<Mob>, round: Int, reach: Double, height: Double): BlockPos {
        fun reseed(enderman: Mob) = enderman.random.setSeed(round * 7919L)
        val first = endermen.first()
        reseed(first)
        val x = Mth.floor(first.x - reach + first.random.nextDouble() * reach * 2)
        val y = Mth.floor(first.y + first.random.nextDouble() * height)
        val z = Mth.floor(first.z - reach + first.random.nextDouble() * reach * 2)
        endermen.forEach(::reseed)
        return BlockPos(x, y, z)
    }

    private fun method(type: Class<*>, name: String): Method =
        type.declaredMethods.first { it.name == name && it.parameterCount == 0 }.apply { isAccessible = true }

    /** `adjustedTickDelay(30)` for a goal that does not tick every tick. */
    private const val BEE_GROWS_ONCE_IN = 15
    private val GOAL_POS = MoveToBlockGoal::class.java.getDeclaredField("blockPos").apply { isAccessible = true }
    private val LAY_EGG_COUNTER = Turtle::class.java.getDeclaredField("layEggCounter").apply { isAccessible = true }
    private val BURIED = BrushableBlockEntity::class.java.getDeclaredField("item").apply { isAccessible = true }
    private val BRUSH_COUNT = BrushableBlockEntity::class.java.getDeclaredField("brushCount").apply { isAccessible = true }
}
