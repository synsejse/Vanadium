package com.synsenetwork.vanadium.integration

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.tags.FluidTags
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityFluidInteraction
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.InsideBlockEffectApplier
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.SlabType
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator
import net.minecraft.world.phys.Vec3
import kotlin.random.Random

/**
 * Differential parity checks for entity hot-path mixins: `Entity.isInWall`, `Entity.checkInsideBlocks`,
 * `EntityFluidInteraction.getFluidHeight` and `LivingEntity.hasLineOfSight` against vanilla's own methods
 * ([withVanillaPaths]), and the packed path-type cache against uncached lookups across a block change.
 */
internal object EntityHotPathChecks {
    private const val CHUNK_X = 40
    private const val CHUNK_Z = -40
    private val ORIGIN = BlockPos(CHUNK_X * 16 + 8, 150, CHUNK_Z * 16 + 8)

    fun run(level: ServerLevel) {
        level.setChunkForced(CHUNK_X, CHUNK_Z, true)
        level.getChunk(CHUNK_X, CHUNK_Z)
        try {
            val suffocating = checkIsInWall(level)
            val insideHits = checkInsideBlocksParity(level)
            val inFluid = checkFluidHeightParity(level)
            val losClear = checkHasLineOfSightParity(level)
            checkPathTypeCache(level)
            println("ENTITY_HOT_PATH_CHECKS_PASSED inWall=$suffocating insideBlocks=$insideHits inFluid=$inFluid losClear=$losClear")
        } finally {
            for (pos in BlockPos.betweenClosed(ORIGIN.offset(-4, -3, -4), ORIGIN.offset(4, 3, 4))) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS)
            }
            level.setChunkForced(CHUNK_X, CHUNK_Z, false)
        }
    }

    private fun checkIsInWall(level: ServerLevel): Int {
        val palette = listOf(
            Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(),
            Blocks.GLASS.defaultBlockState(), Blocks.SOUL_SAND.defaultBlockState(), Blocks.MUD.defaultBlockState(),
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP),
            Blocks.OAK_STAIRS.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(),
        )
        val entities = listOf<EntityType<out Entity>>(EntityTypes.ZOMBIE, EntityTypes.IRON_GOLEM, EntityTypes.CHICKEN)
            .map { it.create(level, EntitySpawnReason.COMMAND)!! }
        val random = Random(26)
        var inWall = 0
        var cases = 0
        repeat(150) {
            val placed = HashMap<BlockPos, BlockState>()
            for (pos in BlockPos.betweenClosed(ORIGIN.offset(-2, -1, -2), ORIGIN.offset(2, 1, 2))) {
                val state = palette[random.nextInt(palette.size)]
                level.setBlock(pos, state, Block.UPDATE_CLIENTS)
                placed[pos.immutable()] = state
            }
            for (pos in placed.keys) check(level.getBlockState(pos) == placed[pos], "fixture block at $pos was not placed")
            for (entity in entities) repeat(12) { sample ->
                // Eyes inside the middle block and on its faces and edges, so boxes straddle block boundaries.
                fun coordinate(base: Int): Double = when (sample % 4) {
                    0 -> base + random.nextInt(0, 3) * 0.5
                    else -> base - 0.5 + random.nextDouble() * 2.0
                }
                val eyeY = if (sample % 3 == 0) ORIGIN.y + random.nextInt(0, 3) * 0.5 else ORIGIN.y - 0.25 + random.nextDouble() * 1.5
                entity.setPos(coordinate(ORIGIN.x), eyeY - entity.eyeHeight, coordinate(ORIGIN.z))
                entity.noPhysics = sample == 11
                val expected = withVanillaPaths { entity.isInWall() }
                check(entity.isInWall() == expected) {
                    "isInWall ${entity.type} at ${entity.position()} (eye ${entity.eyeY}, noPhysics ${entity.noPhysics}) " +
                        "was ${!expected}, vanilla $expected"
                }
                cases++
                if (expected) inWall++
            }
        }
        check(inWall in 1 until cases, "isInWall fixtures need both outcomes: $inWall of $cases")
        return inWall
    }

    private fun checkInsideBlocksParity(level: ServerLevel): Int {
        val checkMethod = Entity::class.java.getDeclaredMethod(
            "checkInsideBlocks",
            List::class.java,
            InsideBlockEffectApplier.StepBasedCollector::class.java,
        ).apply { isAccessible = true }
        val stuckSpeedField = Entity::class.java.getDeclaredField("stuckSpeedMultiplier").apply { isAccessible = true }

        val palette = listOf(
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.COBWEB.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.POWDER_SNOW.defaultBlockState(),
            Blocks.SWEET_BERRY_BUSH.defaultBlockState(),
            Blocks.HONEY_BLOCK.defaultBlockState(),
            Blocks.SOUL_SAND.defaultBlockState(),
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
            Blocks.CAULDRON.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
        )
        val types = listOf<EntityType<out Entity>>(
            EntityTypes.ZOMBIE,
            EntityTypes.CHICKEN,
            EntityTypes.IRON_GOLEM,
            EntityTypes.SHULKER,
        )
        val random = Random(2631)
        var hitEffects = 0
        var cases = 0

        repeat(40) { round ->
            for (pos in BlockPos.betweenClosed(ORIGIN.offset(-4, -2, -4), ORIGIN.offset(4, 2, 4))) {
                val state = if (round == 0) Blocks.AIR.defaultBlockState() else palette[random.nextInt(palette.size)]
                level.setBlock(pos, state, Block.UPDATE_CLIENTS)
            }
            for (type in types) {
                repeat(8) { sample ->
                    val from = Vec3(
                        ORIGIN.x - 1.5 + random.nextDouble() * 3.0,
                        ORIGIN.y - 0.5 + random.nextDouble() * 1.5,
                        ORIGIN.z - 1.5 + random.nextDouble() * 3.0,
                    )
                    val delta = when (sample) {
                        // Stationary / sub-epsilon (Case A)
                        0 -> Vec3(0.0, 0.0, 0.0)
                        1 -> Vec3(1.0E-6, -1.0E-6, 1.0E-6)
                        // Small move within same block bounds (Case B)
                        2 -> Vec3(0.03, 0.0, -0.02)
                        // Axis-aligned negative boundary hit
                        3 -> Vec3(-0.35, 0.0, 0.0)
                        // Diagonal across block boundary (Case C)
                        4 -> Vec3(0.85, 0.35, -0.75)
                        // Fast >1 block move (movedFar = true)
                        5 -> Vec3(2.4, -0.8, 1.9)
                        // Fast multi-step move exceeding 16 steps when combined
                        6 -> Vec3(-3.2, 0.6, -2.7)
                        else -> Vec3(random.nextDouble(-1.8, 1.8), random.nextDouble(-1.0, 1.0), random.nextDouble(-1.8, 1.8))
                    }
                    val to = from.add(delta)
                    val movement = if (sample % 2 == 0) {
                        Entity.Movement(from, to, delta)
                    } else {
                        Entity.Movement(from, to)
                    }

                    val actualEnt = type.create(level, EntitySpawnReason.COMMAND)!!
                    val expectedEnt = type.create(level, EntitySpawnReason.COMMAND)!!
                    actualEnt.setPos(to.x, to.y, to.z)
                    expectedEnt.setPos(to.x, to.y, to.z)

                    val actualCollector = InsideBlockEffectApplier.StepBasedCollector()
                    val expectedCollector = InsideBlockEffectApplier.StepBasedCollector()
                    checkMethod.invoke(actualEnt, listOf(movement), actualCollector)
                    withVanillaPaths { checkMethod.invoke(expectedEnt, listOf(movement), expectedCollector) }

                    actualCollector.applyAndClear(actualEnt)
                    expectedCollector.applyAndClear(expectedEnt)

                    check(actualEnt.isInPowderSnow == expectedEnt.isInPowderSnow) {
                        "checkInsideBlocks isInPowderSnow mismatch for $type sample=$sample from=$from to=$to: " +
                            "actual=${actualEnt.isInPowderSnow} expected=${expectedEnt.isInPowderSnow}"
                    }
                    check(actualEnt.remainingFireTicks == expectedEnt.remainingFireTicks) {
                        "checkInsideBlocks fireTicks mismatch for $type sample=$sample from=$from to=$to: " +
                            "actual=${actualEnt.remainingFireTicks} expected=${expectedEnt.remainingFireTicks}"
                    }
                    val actualStuck = stuckSpeedField.get(actualEnt) as Vec3
                    val expectedStuck = stuckSpeedField.get(expectedEnt) as Vec3
                    check(actualStuck == expectedStuck) {
                        "checkInsideBlocks stuckSpeed mismatch for $type sample=$sample from=$from to=$to: " +
                            "actual=$actualStuck expected=$expectedStuck"
                    }
                    check(actualEnt.fallDistance == expectedEnt.fallDistance) {
                        "checkInsideBlocks fallDistance mismatch for $type sample=$sample from=$from to=$to: " +
                            "actual=${actualEnt.fallDistance} expected=${expectedEnt.fallDistance}"
                    }
                    if (actualEnt.isInPowderSnow || actualStuck != Vec3.ZERO) hitEffects++
                    cases++
                }
            }
        }
        check(hitEffects > 0, "checkInsideBlocks fixture never triggered an inside-block effect across $cases cases")
        return hitEffects
    }

    /**
     * Fluid heights after vanilla's own `update`, read through the indexed scan and vanilla's. Entities keep their
     * interaction across rounds, so tracker lists carry several fluids (still and flowing water are separate trackers)
     * and trackers reset to zero height, in vanilla's order.
     */
    private fun checkFluidHeightParity(level: ServerLevel): Int {
        val interactionField = Entity::class.java.getDeclaredField("fluidInteraction").apply { isAccessible = true }
        val palette = listOf(
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3),
            Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 7),
            Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 8),
            Blocks.LAVA.defaultBlockState(),
            Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 4),
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.WATERLOGGED, true),
        )
        val tags = listOf(FluidTags.WATER, FluidTags.LAVA, FluidTags.ENTITY_FLOATABLE)
        val entities = listOf<EntityType<out Entity>>(EntityTypes.ZOMBIE, EntityTypes.CHICKEN, EntityTypes.IRON_GOLEM)
            .map { it.create(level, EntitySpawnReason.COMMAND)!! }
        val random = Random(2634)
        var inWater = 0
        var inLava = 0
        var cases = 0
        repeat(40) { round ->
            for (pos in BlockPos.betweenClosed(ORIGIN.offset(-2, -1, -2), ORIGIN.offset(2, 1, 2))) {
                val state = if (round == 0) Blocks.AIR.defaultBlockState() else palette[random.nextInt(palette.size)]
                level.setBlock(pos, state, Block.UPDATE_CLIENTS)
            }
            for (entity in entities) repeat(10) { sample ->
                entity.setPos(
                    ORIGIN.x - 1.0 + random.nextDouble() * 3.0,
                    ORIGIN.y - 1.5 + random.nextDouble() * 2.0,
                    ORIGIN.z - 1.0 + random.nextDouble() * 3.0,
                )
                val interaction = interactionField.get(entity) as EntityFluidInteraction
                interaction.update(entity, sample % 2 == 0)
                for (tag in tags) {
                    val expected = withVanillaPaths { entity.getFluidHeight(tag) }
                    val actual = entity.getFluidHeight(tag)
                    check(actual == expected) {
                        "getFluidHeight(${tag.location()}) ${entity.type} at ${entity.position()} round=$round " +
                            "sample=$sample was $actual, vanilla $expected"
                    }
                    check(interaction.isInFluid(tag) == withVanillaPaths { interaction.isInFluid(tag) }) {
                        "isInFluid(${tag.location()}) ${entity.type} at ${entity.position()} differs from vanilla"
                    }
                }
                if (entity.getFluidHeight(FluidTags.WATER) > 0.0) inWater++
                if (entity.getFluidHeight(FluidTags.LAVA) > 0.0) inLava++
                cases++
            }
        }
        check(inWater > 0 && inLava > 0 && inWater + inLava < cases) {
            "fluid height fixtures need water ($inWater), lava ($inLava) and dry cases of $cases"
        }
        return inWater + inLava
    }

    private fun checkHasLineOfSightParity(level: ServerLevel): Int {
        val palette = listOf(
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.GLASS.defaultBlockState(),
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
            Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP),
            Blocks.OAK_STAIRS.defaultBlockState(),
            Blocks.OAK_FENCE.defaultBlockState(),
            Blocks.SHORT_GRASS.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.SCAFFOLDING.defaultBlockState(),
            Blocks.CAULDRON.defaultBlockState(),
        )
        val viewer = EntityTypes.ZOMBIE.create(level, EntitySpawnReason.COMMAND)!!
        val target = EntityTypes.VILLAGER.create(level, EntitySpawnReason.COMMAND)!!
        val blockModes = listOf(ClipContext.Block.COLLIDER, ClipContext.Block.VISUAL, ClipContext.Block.OUTLINE)
        val fluidModes = listOf(ClipContext.Fluid.NONE, ClipContext.Fluid.ANY, ClipContext.Fluid.SOURCE_ONLY)
        val random = Random(2633)
        var clear = 0
        var blocked = 0

        repeat(25) { round ->
            for (pos in BlockPos.betweenClosed(ORIGIN.offset(-4, -2, -4), ORIGIN.offset(4, 2, 4))) {
                val state = if (round == 0) Blocks.AIR.defaultBlockState() else palette[random.nextInt(palette.size)]
                level.setBlock(pos, state, Block.UPDATE_CLIENTS)
            }
            repeat(30) { sample ->
                val vx = ORIGIN.x + random.nextDouble(-4.5, 5.5)
                val vy = ORIGIN.y + random.nextDouble(-2.0, 2.5)
                val vz = ORIGIN.z + random.nextDouble(-4.5, 5.5)
                val tx: Double
                val ty: Double
                val tz: Double
                when (sample) {
                    // Identical eye positions
                    0 -> { tx = vx; ty = vy + viewer.eyeHeight; tz = vz }
                    // Sub-epsilon distance
                    1 -> { tx = vx + 1.0E-5; ty = vy + viewer.eyeHeight; tz = vz }
                    // Over 128-block distance limit
                    2 -> { tx = vx + 129.0; ty = vy + viewer.eyeHeight; tz = vz }
                    // Axis-aligned face grazing ray
                    3 -> { tx = ORIGIN.x + 4.0; ty = ORIGIN.y.toDouble(); tz = ORIGIN.z.toDouble() }
                    else -> {
                        tx = ORIGIN.x + random.nextDouble(-4.5, 5.5)
                        ty = ORIGIN.y + random.nextDouble(-2.0, 3.0)
                        tz = ORIGIN.z + random.nextDouble(-4.5, 5.5)
                    }
                }
                viewer.setPos(vx, vy, vz)
                target.setPos(tx, ty - target.eyeHeight, tz)

                val bMode = blockModes[sample % blockModes.size]
                val fMode = fluidModes[(sample / blockModes.size) % fluidModes.size]
                val expected = withVanillaPaths { viewer.hasLineOfSight(target, bMode, fMode, ty) }
                val actual = viewer.hasLineOfSight(target, bMode, fMode, ty)
                check(actual == expected) {
                    "hasLineOfSight mismatch round=$round sample=$sample block=$bMode fluid=$fMode " +
                        "from=(${viewer.x},${viewer.eyeY},${viewer.z}) to=($tx,$ty,$tz): actual=$actual expected=$expected"
                }
                if (expected) clear++ else blocked++
            }
        }
        check(clear > 50 && blocked > 50, "hasLineOfSight fixtures need both clear ($clear) and blocked ($blocked) outcomes")
        return clear
    }

    private fun checkPathTypeCache(level: ServerLevel) {
        val cache = level.pathTypeCache
        val positions = BlockPos.betweenClosed(ORIGIN.offset(-2, -2, -2), ORIGIN.offset(2, 2, 2)).map { it.immutable() }
        val states = listOf(Blocks.AIR, Blocks.STONE, Blocks.WATER, Blocks.LAVA, Blocks.OAK_FENCE, Blocks.CACTUS, Blocks.OAK_LEAVES)
        repeat(3) { round ->
            for ((i, pos) in positions.withIndex()) {
                level.setBlock(pos, states[(i + round) % states.size].defaultBlockState(), Block.UPDATE_CLIENTS)
            }
            for (pos in positions) {
                val expected = WalkNodeEvaluator.getPathTypeFromState(level, pos)
                check(cache.getOrCompute(level, pos) == expected, "path type at $pos: cache miss differs from $expected")
                check(cache.getOrCompute(level, pos) == expected, "path type at $pos: cache hit differs from $expected")
            }
        }
    }
}
