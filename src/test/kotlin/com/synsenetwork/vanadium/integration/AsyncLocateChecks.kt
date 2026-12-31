package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.locate.EyesOfEnder
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderSet
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.Registries
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.CommonListenerCookie
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.server.permissions.LevelBasedPermissionSet
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.dolphin.Dolphin
import net.minecraft.world.entity.projectile.EyeOfEnder
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.structure.BuiltinStructures
import net.minecraft.world.level.saveddata.maps.MapDecorationTypes
import net.minecraft.world.level.saveddata.maps.MapId
import net.minecraft.world.level.storage.loot.LootContext
import net.minecraft.world.level.storage.loot.LootParams
import net.minecraft.world.level.storage.loot.functions.ExplorationMapFunction
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets
import net.minecraft.world.level.storage.loot.parameters.LootContextParams
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec2
import net.minecraft.world.phys.Vec3

/**
 * Live checks for `asyncLocate`: `/locate` (structure, biome, POI), explorer maps, Eyes of Ender, and
 * dolphin treasure searches. Uses the Nether for real ungenerated-chunk structure generation (the
 * integration overworld is superflat with no structures) and the overworld for POI, biome, not-found,
 * dolphin and Eye-of-Ender checks.
 */
internal object AsyncLocateChecks {
    private val ORIGIN = BlockPos(0, 100, 0)
    private val POI_POS = BlockPos(4, 100, 4)

    fun schedule(level: ServerLevel, ticked: TickedChecks) {
        val server = level.server
        val nether = checkNotNull(server.getLevel(Level.NETHER)) { "missing nether level" }
        val poiMessages = CopyOnWriteArrayList<String>()
        val biomeMessages = CopyOnWriteArrayList<String>()
        val fortressMessages = CopyOnWriteArrayList<String>()
        val notFoundMessages = CopyOnWriteArrayList<String>()
        val invalidMessages = CopyOnWriteArrayList<String>()
        var previousPoiBlock: BlockState? = null
        var targetBiomeId = ""
        var mapStack = ItemStack.EMPTY
        var mapCopy = ItemStack.EMPTY
        var mapId: MapId? = null
        var notFoundMapStack = ItemStack.EMPTY
        var expectedFortressPos: BlockPos? = null
        var dolphin: Dolphin? = null
        val savedWater = ArrayList<Pair<BlockPos, BlockState>>()

        ticked.then("async locate: dispatch /locate commands") {
            check(VanadiumServer.instance()!!.asyncLocate().isEnabled) { "asyncLocate should be enabled during integration checks" }
            level.getChunkAt(ORIGIN)
            previousPoiBlock = level.getBlockState(POI_POS)
            level.setBlockAndUpdate(POI_POS, Blocks.BLAST_FURNACE.defaultBlockState())
            targetBiomeId = level.getBiome(ORIGIN).unwrapKey().orElseThrow().identifier().toString()

            server.commands.performPrefixedCommand(captureSource(level, ORIGIN, poiMessages), "locate poi minecraft:armorer")
            server.commands.performPrefixedCommand(captureSource(level, ORIGIN, biomeMessages), "locate biome $targetBiomeId")
            // Nether has real ungenerated chunks and fortresses, exercising ParallelChunkCache.getChunkForSearch.
            server.commands.performPrefixedCommand(captureSource(nether, ORIGIN, fortressMessages), "locate structure minecraft:fortress")
            server.commands.performPrefixedCommand(captureSource(level, ORIGIN, notFoundMessages), "locate structure #minecraft:mineshaft")
            server.commands.performPrefixedCommand(captureSource(level, ORIGIN, invalidMessages), "locate structure minecraft:does_not_exist")
            check(invalidMessages.isNotEmpty()) { "invalid /locate structure should fail synchronously" }
        }

        ticked.awaitAsync("async locate: /locate results", 150) {
            poiMessages.isNotEmpty() && biomeMessages.isNotEmpty() && fortressMessages.isNotEmpty() && notFoundMessages.isNotEmpty()
        }

        ticked.then("async locate: verify /locate parity with sync") {
            val syncPoi = CopyOnWriteArrayList<String>()
            val syncBiome = CopyOnWriteArrayList<String>()
            val syncFortress = CopyOnWriteArrayList<String>()
            val syncNotFound = CopyOnWriteArrayList<String>()
            val previous = Vanadium.config().asyncLocate
            Vanadium.config().asyncLocate = false
            try {
                server.commands.performPrefixedCommand(captureSource(level, ORIGIN, syncPoi), "locate poi minecraft:armorer")
                server.commands.performPrefixedCommand(captureSource(level, ORIGIN, syncBiome), "locate biome $targetBiomeId")
                server.commands.performPrefixedCommand(captureSource(nether, ORIGIN, syncFortress), "locate structure minecraft:fortress")
                server.commands.performPrefixedCommand(captureSource(level, ORIGIN, syncNotFound), "locate structure #minecraft:mineshaft")
            } finally {
                Vanadium.config().asyncLocate = previous
            }
            check(coordinatesOf(poiMessages.first()) == coordinatesOf(syncPoi.first())) {
                "POI locate mismatch: async='${poiMessages.first()}' sync='${syncPoi.first()}'"
            }
            check(coordinatesOf(biomeMessages.first()) == coordinatesOf(syncBiome.first())) {
                "Biome locate mismatch: async='${biomeMessages.first()}' sync='${syncBiome.first()}'"
            }
            check(coordinatesOf(fortressMessages.first()) == coordinatesOf(syncFortress.first())) {
                "Fortress locate mismatch: async='${fortressMessages.first()}' sync='${syncFortress.first()}'"
            }
            check(notFoundMessages.first() == syncNotFound.first()) {
                "Not-found locate mismatch: async='${notFoundMessages.first()}' sync='${syncNotFound.first()}'"
            }
            previousPoiBlock?.let { level.setBlockAndUpdate(POI_POS, it) }
        }

        ticked.then("async locate: dispatch explorer maps") {
            val structures = nether.registryAccess().lookupOrThrow(Registries.STRUCTURE)
            val fortress = HolderSet.direct(structures.getOrThrow(BuiltinStructures.FORTRESS))
            expectedFortressPos = nether.findNearestMapStructure(fortress, ORIGIN, 100, false)
            checkNotNull(expectedFortressPos) { "nether should have a fortress within 100 chunks of origin" }

            val function = ExplorationMapFunction.makeExplorationMap(fortress)
                .setMapDecoration(MapDecorationTypes.RED_X)
                .setZoom(2.toByte())
                .setSearchRadius(100)
                .setSkipKnownStructures(false)
                .build()
            val netherParams = LootParams.Builder(nether)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(ORIGIN))
                .create(LootContextParamSets.CHEST)
            mapStack = function.apply(ItemStack(Items.FILLED_MAP), LootContext.Builder(netherParams).create(Optional.empty()))
            mapId = mapStack.get(DataComponents.MAP_ID)
            checkNotNull(mapId) { "ExplorationMapFunction must allocate MapId immediately" }
            // Simulate a player looting or buying a copy before the async search resolves.
            mapCopy = mapStack.copy()

            // Also verify not-found clears the temporary MapId on the uncopied stack.
            val flatParams = LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(ORIGIN))
                .create(LootContextParamSets.CHEST)
            notFoundMapStack = function.apply(ItemStack(Items.FILLED_MAP), LootContext.Builder(flatParams).create(Optional.empty()))
            checkNotNull(notFoundMapStack.get(DataComponents.MAP_ID)) { "temporary MapId missing before async completion" }
        }

        ticked.awaitAsync("async locate: explorer map completion", 120) {
            val decos = mapStack.get(DataComponents.MAP_DECORATIONS)
            decos != null && decos.decorations().containsKey("+") && notFoundMapStack.get(DataComponents.MAP_ID) == null
        }

        ticked.then("async locate: verify explorer map data and copy") {
            val id = checkNotNull(mapId)
            val target = checkNotNull(expectedFortressPos)
            val entry = mapStack.get(DataComponents.MAP_DECORATIONS)?.decorations()?.get("+")
            checkNotNull(entry) { "original map stack missing '+' target decoration" }
            check(entry.x().toInt() == target.x && entry.z().toInt() == target.z) {
                "map decoration mismatch: got (${entry.x()}, ${entry.z()}) expected $target"
            }
            check(mapCopy.get(DataComponents.MAP_ID) == id) { "copied map lost shared MapId" }
            val savedData = nether.getMapData(id)
            checkNotNull(savedData) { "MapItemSavedData missing for $id" }
            check(savedData.decorations.any { it.type() == MapDecorationTypes.RED_X }) {
                "shared MapItemSavedData missing target decoration for pre-completion copies"
            }
            val expectedScale = 128 * (1 shl savedData.scale.toInt())
            val expectedCenterX = Math.floorDiv(target.x + 64, expectedScale) * expectedScale + expectedScale / 2 - 64
            val expectedCenterZ = Math.floorDiv(target.z + 64, expectedScale) * expectedScale + expectedScale / 2 - 64
            check(savedData.centerX == expectedCenterX && savedData.centerZ == expectedCenterZ) {
                "shared MapItemSavedData center mismatch: got (${savedData.centerX}, ${savedData.centerZ}) expected ($expectedCenterX, $expectedCenterZ)"
            }
            // Verify off-thread ExplorerMap.draw matches vanilla renderBiomePreviewMap byte-for-byte.
            val syncProbe = ItemStack(Items.FILLED_MAP)
            net.minecraft.world.item.MapItem.applyNewSavedData(nether, syncProbe, target.x, target.z, 2.toByte(), true, true)
            net.minecraft.world.item.MapItem.renderBiomePreviewMap(nether, syncProbe)
            val syncData = checkNotNull(net.minecraft.world.item.MapItem.getSavedData(syncProbe, nether))
            check(savedData.colors.contentEquals(syncData.colors)) {
                "off-thread biome preview colors differ from vanilla MapItem.renderBiomePreviewMap"
            }
        }

        val dolphinBase = BlockPos(20, 10, 20)
        ticked.then("async locate: force dolphin chunk") {
            level.resetEmptyTime()
            level.setChunkForced(dolphinBase.x shr 4, dolphinBase.z shr 4, true)
            level.getChunk(dolphinBase.x shr 4, dolphinBase.z shr 4)
        }

        ticked.awaitAsync("async locate: dolphin chunk entity-ticking", 100) {
            level.isPositionEntityTicking(dolphinBase)
        }

        ticked.then("async locate: dispatch dolphin treasure search") {
            for (dx in -2..2) for (dy in -1..3) for (dz in -2..2) {
                val p = dolphinBase.offset(dx, dy, dz)
                savedWater.add(p to level.getBlockState(p))
                val wall = dy == -1 || dx == -2 || dx == 2 || dz == -2 || dz == 2
                val block = if (wall) Blocks.STONE else if (dy <= 1) Blocks.WATER else Blocks.AIR
                level.setBlockAndUpdate(p, block.defaultBlockState())
            }
            val d = checkNotNull(EntityTypes.DOLPHIN.create(level, EntitySpawnReason.COMMAND)) { "failed to create dolphin" }
            d.setPos(dolphinBase.x + 0.5, dolphinBase.y + 0.5, dolphinBase.z + 0.5)
            d.setGotFish(true)
            d.airSupply = d.maxAirSupply
            level.addFreshEntity(d)
            dolphin = d
        }

        ticked.awaitAsync("async locate: dolphin treasure completion", 120) {
            val d = checkNotNull(dolphin)
            // Superflat overworld has no dolphin structures, so the async locate resolves null -> stuck -> gotFish=false.
            !d.gotFish() && VanadiumServer.instance()!!.asyncLocate().inFlight() == 0
        }

        ticked.then("async locate: verify dolphin cleanup and Eye of Ender") {
            val d = checkNotNull(dolphin)
            d.remove(Entity.RemovalReason.DISCARDED)
            for ((p, state) in savedWater) level.setBlockAndUpdate(p, state)
            savedWater.clear()
            level.setChunkForced(dolphinBase.x shr 4, dolphinBase.z shr 4, false)

            val profile = GameProfile(UUID.randomUUID(), "AsyncLocateEye")
            val player = ServerPlayer(server, level, profile, ClientInformation.createDefault())
            player.connection = object : ServerGamePacketListenerImpl(
                server,
                Connection(PacketFlow.SERVERBOUND),
                player,
                CommonListenerCookie.createInitial(profile, false),
            ) {
                override fun send(packet: Packet<*>) {}
            }
            player.setPos(ORIGIN.x + 0.5, ORIGIN.y.toDouble(), ORIGIN.z + 0.5)
            val eyeStack = ItemStack(Items.ENDER_EYE, 2)
            player.setItemInHand(InteractionHand.MAIN_HAND, eyeStack)
            // Flat overworld has no stronghold placements: must return CONSUME immediately without consuming an eye.
            check(!EyesOfEnder.canFindAnything(level)) { "flat overworld should report no stronghold placements" }
            val result = Items.ENDER_EYE.use(level, player, InteractionHand.MAIN_HAND)
            check(result == InteractionResult.CONSUME) { "expected CONSUME with no stronghold placements, got $result" }
            check(eyeStack.count == 2) { "eye should not be consumed when no stronghold placements exist" }

            // Also verify the async launch helper spawns EyeOfEnder and consumes one eye cleanly.
            EyesOfEnder.launch(level, player, eyeStack, BlockPos(200, 64, 200))
            val eyes = level.getEntitiesOfClass(EyeOfEnder::class.java, AABB(ORIGIN).inflate(32.0))
            check(eyes.isNotEmpty() && eyeStack.count == 1) { "EyesOfEnder.launch did not spawn eye and consume 1 stack item" }
            for (eye in eyes) eye.remove(Entity.RemovalReason.DISCARDED)
            println("ASYNC_LOCATE_CHECKS_PASSED")
        }
    }

    private fun captureSource(level: ServerLevel, pos: BlockPos, out: CopyOnWriteArrayList<String>): CommandSourceStack {
        val sink = object : CommandSource {
            override fun sendSystemMessage(component: Component) {
                out.add(component.string)
            }

            override fun acceptsSuccess(): Boolean = true

            override fun acceptsFailure(): Boolean = true

            override fun shouldInformAdmins(): Boolean = false
        }
        return CommandSourceStack(
            sink,
            Vec3.atCenterOf(pos),
            Vec2.ZERO,
            level,
            LevelBasedPermissionSet.OWNER,
            Component.literal("AsyncLocateChecks"),
            level.server,
        )
    }

    private val COORD_PATTERN = Regex("\\[-?\\d+,\\s*(?:-?\\d+|~),\\s*-?\\d+]")

    private fun coordinatesOf(message: String): String =
        checkNotNull(COORD_PATTERN.find(message)?.value) { "locate output missing coordinates: '$message'" }
}
