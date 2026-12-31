package com.synsenetwork.vanadium.crowdbench

import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.live.runCommand
import java.util.SplittableRandom
import kotlin.math.abs
import jdk.jfr.Category
import jdk.jfr.Event
import jdk.jfr.Label
import jdk.jfr.Name
import jdk.jfr.StackTrace
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.entity.item.PrimedTnt
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.storage.LevelData
import net.minecraft.world.phys.Vec3

/**
 * What makes a running server stutter: one thing after another happens in the middle of the crowd (`crowd.stutters`), and
 * the bench reports the longest tick and what the clients felt after each.
 */
internal class Stutters(private val level: ServerLevel, private val radius: Int, private val ground: Int, private val join: (Int) -> Unit,
                        private val leave: (ServerPlayer) -> Unit) {
    /** [run] happens at the end of a tick, once [ready]; what it asked for has happened once [done]. It takes [leaving] players out of the crowd. */
    class Cause(val name: String, val run: () -> Unit, val leaving: Int = 0, val ready: () -> Boolean = { true }, val done: () -> Boolean = { true })

    private val server = level.server
    private val random = SplittableRandom(99)
    private val summoned = ArrayList<Mob>()
    private var players = 0
    private val travellers = ArrayList<ServerPlayer>()

    /** Each leads to other places, so that a cause given several times finds new terrain every time. */
    private var journeys = 0
    private val pigs = ArrayList<Pig>()
    private val gateways = List(5) { ServerLevel.END_SPAWN_POINT.offset(0, 5, 16 * (it - 2)) }

    /** No two of them lead to the same place. */
    private val returnPortals = List(20) { BlockPos(40 * (it % 5 - 2) + 20, 64, 40 * (it / 5 - 2) + 20) }

    private val all = listOf(
        Cause("nothing", {}),
        Cause("autosave", { autoSave.invoke(server) }) { VanadiumServer.instance()!!.spareTime().isEmpty() },
        Cause("join_20", { players = server.playerCount; join(JOINING) }) { server.playerCount >= players + JOINING },
        Cause("summon_500", { summon(500) }),
        Cause("kill_500", { summoned.forEach { it.kill(level) } }),
        Cause("tnt_40", ::explode),
        Cause("fill_64000", { fill(Blocks.STONE) }),
        Cause("clear_64000", { fill(Blocks.AIR) }),
        Cause("locate", { server.runCommand("locate structure minecraft:stronghold") }),
        Cause("new_terrain_10", { travel(10) }, leaving = 10) { travellers.none { it.touchingUnloadedChunk() } },
        Cause("new_terrain_20", { travel(20) }, leaving = 20) { travellers.none { it.touchingUnloadedChunk() } },
        Cause("respawn_20", ::die, leaving = 20) { travellers.all { hasArrived(server.playerList.getPlayer(it.uuid), Level.OVERWORLD) } },
        Cause("nether_portal_20", { enter(Blocks.NETHER_PORTAL) }, leaving = 20) { travellers.all { hasArrived(it, Level.NETHER) } },
        // After nether_portal_20, whose players return.
        Cause("nether_return_20", ::returnFromNether, ready = { returnPortals.all(level(Level.NETHER)::isLoaded) }) {
            travellers.all { hasArrived(it, Level.OVERWORLD) }
        },
        Cause("end_portal_20", { enter(Blocks.END_PORTAL) }, leaving = 20) { travellers.all { hasArrived(it, Level.END) } },
        // After end_portal_20, whose players keep the End loaded.
        Cause("gateway_5", ::openGateways, ready = { gateways.all(level(Level.END)::isPositionEntityTicking) }) { pigs.all { it.x > OUTER_ISLANDS } },
        // Last: they stay.
        Cause("overload", { summon(OVERLOAD) }),
    )

    /** The causes that `crowd.stutters` names, none or all of them. */
    fun select(names: String): List<Cause> {
        if (names.isEmpty()) return emptyList()
        if (names == "all") return all
        return names.split(',').map { name -> requireNotNull(all.find { it.name == name }) { "no stutter '$name'; there are ${all.map { it.name }}" } }
    }

    private fun coordinate() = random.nextDouble(-radius + 2.0, radius - 2.0)

    private fun summon(count: Int) {
        repeat(count) {
            val zombie = checkNotNull(EntityTypes.ZOMBIE.create(level, EntitySpawnReason.COMMAND)) { "could not create a zombie" }
            zombie.snapTo(coordinate(), ground.toDouble(), coordinate(), 0f, 0f)
            level.addFreshEntity(zombie)
            summoned.add(zombie)
        }
    }

    private fun explode() {
        repeat(40) {
            val tnt = PrimedTnt(level, coordinate(), ground.toDouble(), coordinate(), null)
            tnt.fuse = 1
            level.addFreshEntity(tnt)
        }
    }

    /** 40 x 40 x 40 blocks above the crowd, as a world editor sets them. */
    private fun fill(block: Block) {
        val corner = BlockPos(-20, ground + 40, -20)
        for (pos in BlockPos.betweenClosed(corner, corner.offset(39, 39, 39))) level.setBlock(pos, block.defaultBlockState(), Block.UPDATE_ALL)
    }

    /** The next travellers: players who are still in the crowd. */
    private fun choose(count: Int) {
        travellers.clear()
        travellers.addAll(server.playerList.players.filter { it.level() === level && abs(it.x) < radius + 1 && abs(it.z) < radius + 1 }.take(count))
        check(travellers.size == count) { "only ${travellers.size} players are left in the crowd" }
        travellers.forEach(leave)
    }

    /** Players each go where nobody has been. */
    private fun travel(count: Int) {
        choose(count)
        journeys++
        for ((i, player) in travellers.withIndex()) {
            player.connection.teleport(TERRAIN * journeys + 1_000.0 * i, ground.toDouble(), TERRAIN * journeys.toDouble(), 0f, 0f)
        }
    }

    /** Twenty players die, and each has their respawn place where nobody has been. */
    private fun die() {
        choose(20)
        for ((i, player) in travellers.withIndex()) {
            val place = BlockPos(-TERRAIN.toInt() - 1_000 * i, ground, -TERRAIN.toInt())
            player.setRespawnPosition(ServerPlayer.RespawnConfig(LevelData.RespawnData.of(Level.OVERWORLD, place, 0f, 0f), true), false)
            player.kill(level)
        }
    }

    /** Twenty players each stand in a [portal] of their own above the crowd, to a dimension where nobody has been. */
    private fun enter(portal: Block) {
        choose(20)
        for ((i, player) in travellers.withIndex()) {
            val pos = BlockPos(2 * (i % 5), ground + 20, 2 * (i / 5))
            level.setBlock(pos, portal.defaultBlockState(), Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE)
            player.connection.teleport(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5, 0f, 0f)
        }
    }

    private fun level(dimension: ResourceKey<Level>) = checkNotNull(server.getLevel(dimension)) { "no $dimension" }

    /** Each through a portal of their own, to a part of the overworld where nobody has been and no portal is in reach. */
    private fun returnFromNether() {
        val nether = level(Level.NETHER)
        travellers.clear()
        travellers.addAll(server.playerList.players.filter { it.level() === nether })
        check(travellers.size == 20) { "${travellers.size} players are in the Nether" }
        for ((player, pos) in travellers.zip(returnPortals)) {
            nether.setBlock(pos.above(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE)
            nether.setBlock(pos, Blocks.NETHER_PORTAL.defaultBlockState(), Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE)
            player.connection.teleport(pos.x + 0.5, pos.y.toDouble(), pos.z + 0.5, 0f, 0f)
            // They have just come through a portal.
            player.portalCooldown = 0
        }
    }

    /** They are there, and so is what they see first. */
    private fun hasArrived(player: ServerPlayer?, dimension: ResourceKey<Level>) = player != null && player.isAlive &&
        player.level().dimension() == dimension && player.connection.hasClientLoaded() && !player.touchingUnloadedChunk()

    /** Five gateways that nobody has used, each with a pig inside: the first use looks for the other end and builds it. */
    private fun openGateways() {
        val end = level(Level.END)
        for (pos in gateways) {
            end.setBlockAndUpdate(pos, Blocks.END_GATEWAY.defaultBlockState())
            val pig = checkNotNull(EntityTypes.PIG.create(end, EntitySpawnReason.COMMAND)) { "could not create a pig" }
            pig.isNoGravity = true
            pig.setPos(Vec3.atBottomCenterOf(pos))
            end.addFreshEntity(pig)
            pigs.add(pig)
        }
    }

    @Name("crowd.Stutter")
    @Label("Crowd Stutter")
    @Category("Vanadium")
    @StackTrace(false)
    class Window(@field:Label("Cause") @JvmField val cause: String) : Event()

    companion object {
        const val JOINING = 20

        /** Zombies, more than a server this size can tick in time. */
        private const val OVERLOAD = 4_000

        /** Long enough for the next autosave to find changed chunks again, and for a stutter to pass. */
        const val TICKS = 80

        /** What a cause asked for may take this long. */
        const val LIMIT = 600
        private const val TERRAIN = 20_000.0
        private const val OUTER_ISLANDS = 500.0
        private val autoSave = MinecraftServer::class.java.getDeclaredMethod("autoSave").apply { isAccessible = true }
    }
}
