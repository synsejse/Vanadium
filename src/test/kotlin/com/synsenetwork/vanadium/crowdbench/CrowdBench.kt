package com.synsenetwork.vanadium.crowdbench

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.diagnostics.PerformanceResults
import com.synsenetwork.vanadium.live.BotClient
import com.synsenetwork.vanadium.live.BotTraffic
import com.synsenetwork.vanadium.live.ClientProtocol
import com.synsenetwork.vanadium.live.LiveServer
import com.synsenetwork.vanadium.live.TickLog
import com.synsenetwork.vanadium.live.UptimeClock
import com.synsenetwork.vanadium.live.WindowCounters
import com.synsenetwork.vanadium.live.WindowTiming
import com.synsenetwork.vanadium.live.formatValue
import com.synsenetwork.vanadium.live.line
import com.synsenetwork.vanadium.live.runCommand
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import java.io.BufferedWriter
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.SplittableRandom
import jdk.jfr.Recording
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks

/**
 * Manual crowd benchmark, packaged only by crowdBenchJar and run by `runCrowdBench`: many players and many mobs in one
 * small fenced area at night. The players are [BotClient]s on real TCP connections, so login, packet decoding, packet
 * encoding, compression and the network threads are part of the measured server. Paced at 20 TPS, as clients are.
 *
 * Besides tick time and CPU by thread role it reports what a client sees: the gaps between updates and the time until a
 * block action is acknowledged. The bots share the machine and the JVM; their CPU is reported apart (`client_cpu_ms`).
 *
 * `crowd.stutters` then has things happen that make servers stutter ([Stutters]); they are part of the result.
 *
 * With `crowd.compare` every other window changes some live options, in the order A B B A, and [Comparison] says what
 * that made of each figure. Windows follow [SETTLING_TICKS] after a change, and the warm-up has run both ways.
 *
 * Writes `crowd-bench/windows.csv`, `threads.csv`, `packets.csv` (what the clients received over all windows, by type)
 * and a `crowd-bench` result, then stops through [LiveServer.finish].
 */
class CrowdBench : ModInitializer {
    override fun onInitialize() {
        LiveServer.takeTurn()
        ServerLifecycleEvents.SERVER_STARTED.register { Run(it).start() }
    }

    private enum class Phase { JOIN, WARMUP, SETTLE, MEASURE, PREPARE, STUTTER, DONE }

    private class Run(private val server: MinecraftServer) {
        private val players = Integer.getInteger("vanadium.crowd.players")
        private val mobs = Integer.getInteger("vanadium.crowd.mobs")
        private val items = Integer.getInteger("vanadium.crowd.items")
        private val radius = Integer.getInteger("vanadium.crowd.radius")
        private val warmupTicks = Integer.getInteger("vanadium.crowd.warmup")
        private val windowTicks = Integer.getInteger("vanadium.crowd.window")
        private val windows = Integer.getInteger("vanadium.crowd.windows")
        private val clientThreads = Integer.getInteger("vanadium.crowd.clientThreads")
        private val stutters = System.getProperty("vanadium.crowd.stutters")
        private val comparison = System.getProperty("vanadium.crowd.compare").takeIf { it.isNotEmpty() }?.let { Comparison(server, it) }
        private val jfr = java.lang.Boolean.getBoolean("vanadium.live.jfr")

        private val level = server.overworld()
        private val random = SplittableRandom(4711)
        private val traffic = BotTraffic()
        private val bots = ArrayList<BotClient>()
        private val population = ArrayList<Mob>()
        private val litter = ArrayList<ItemEntity>()
        private val clock = UptimeClock.calibrate()
        private val counters = WindowCounters(server)
        private val output: Path = Files.createDirectories(Path.of("crowd-bench"))
        private val csv: BufferedWriter = Files.newBufferedWriter(output.resolve("windows.csv"))
        private val rows = JsonArray()
        private val tickLog = TickLog()
        private val group = MultiThreadIoEventLoopGroup(clientThreads,
            Thread.ofPlatform().daemon().name(WindowCounters.CLIENT_THREADS, 0).factory(), NioIoHandler.newFactory())
        private var recording: Recording? = null
        private var phase = Phase.JOIN
        private var phaseTicks = 0
        private var window = 0
        private var windowStart = 0L
        private lateinit var causes: List<Stutters.Cause>
        private val stutterRows = JsonArray()
        private var stutter = 0
        private var stutterEvent: Stutters.Window? = null
        /** When the tick ended after which the cause ran. */
        private var stutterTickEnd = 0L
        private var stutterStart = 0L
        private var stutterNanos = 0L
        private var stutterDoneNanos = 0L

        fun start() {
            // Same conditions every run: a clear night without block damage, sleeping or patrols, and portals that take players at once.
            listOf("gamerule advance_weather false", "gamerule advance_time false", "gamerule mob_griefing false", "gamerule spawn_patrols false",
                "gamerule spawn_wandering_traders false", "gamerule players_nether_portal_default_delay 0", "weather clear", "time set 18000")
                .forEach { server.runCommand(it) }
            // Without players the area would unload, and the mobs replaced for that would be too many once it is back.
            val chunks = SectionPos.blockToSectionCoord(-radius - 1)..SectionPos.blockToSectionCoord(radius + 1)
            for (x in chunks) for (z in chunks) level.setChunkForced(x, z, true)
            fence()
            fill()
            causes = Stutters(level, radius, GROUND, join = { count -> for (i in players until players + count) bots[i].connect(group) },
                leave = { player -> bots.first { it.name == player.gameProfile.name }.travels = true }).select(stutters)
            val leaving = causes.sumOf { it.leaving }
            check(leaving <= players) { "crowd.stutters takes $leaving players out of the crowd, which has $players" }
            val address = InetSocketAddress("127.0.0.1", server.port)
            val protocol = ClientProtocol(server.registryAccess())
            repeat(players + if (causes.isEmpty()) 0 else Stutters.JOINING) { bots.add(BotClient(it, protocol, traffic, radius - 1.0, address)) }
            ServerTickEvents.END_SERVER_TICK.register { current -> if (current === server) onTickEnd() }
            println("CROWD_BENCH_SETUP players=$players mobs=$mobs items=$items radius=$radius")
        }

        /** Keeps the crowd together: two rows of fence around the area. */
        private fun fence() {
            val ring = ArrayList<BlockPos>()
            for (i in -radius - 1..radius + 1) for (j in listOf(-radius - 1, radius + 1)) {
                ring.add(BlockPos(i, GROUND, j))
                ring.add(BlockPos(j, GROUND, i))
            }
            for (pos in ring) for (y in 0..1) level.setBlock(pos.above(y), Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_ALL)
            for (pos in ring) for (y in 0..1) {
                level.setBlock(pos.above(y), Block.updateFromNeighbourShapes(level.getBlockState(pos.above(y)), level, pos.above(y)), Block.UPDATE_ALL)
            }
        }

        private fun coordinate() = random.nextDouble(-radius + 1.0, radius - 1.0)

        /** Replaces the mobs that died and the items that were picked up, so every window measures the same crowd. */
        private fun fill() {
            population.removeIf { it.isRemoved }
            while (population.size < mobs) {
                val type = MOBS[random.nextInt(MOBS.size)]
                val mob = checkNotNull(type.create(level, EntitySpawnReason.COMMAND)) { "could not create $type" }
                mob.snapTo(coordinate(), GROUND.toDouble(), coordinate(), random.nextDouble(360.0).toFloat(), 0f)
                mob.setPersistenceRequired()
                level.addFreshEntity(mob)
                // Villagers live through the night; players kill the rest.
                if (mob !is Enemy) mob.addEffect(MobEffectInstance(MobEffects.RESISTANCE, MobEffectInstance.INFINITE_DURATION, 4, false, false))
                population.add(mob)
            }
            litter.removeIf { it.isRemoved }
            while (litter.size < items) {
                val item = ItemEntity(level, coordinate(), GROUND + 0.5, coordinate(), ItemStack(Items.WHEAT))
                level.addFreshEntity(item)
                litter.add(item)
            }
        }

        private fun settle(player: ServerPlayer) {
            // The crowd fights back, but no player dies, starves or leaves.
            player.addEffect(MobEffectInstance(MobEffects.RESISTANCE, MobEffectInstance.INFINITE_DURATION, 4, false, false))
            player.addEffect(MobEffectInstance(MobEffects.SATURATION, MobEffectInstance.INFINITE_DURATION, 0, false, false))
            player.connection.teleport(coordinate(), GROUND.toDouble(), coordinate(), 0f, 0f)
        }

        /** Points a twentieth of the bots at an enemy in reach, so each bot attacks about once a second. */
        private fun aim() {
            for (i in server.tickCount % 20 until bots.size step 20) {
                val player = server.playerList.getPlayerByName(bots[i].name) ?: continue
                val enemy = level.getEntities(player, player.boundingBox.inflate(2.0)) { it is Enemy && (it as LivingEntity).isAlive }.firstOrNull() ?: continue
                bots[i].target = enemy.id
            }
        }

        private fun onTickEnd() {
            if (phase == Phase.DONE) return
            val end = clock.now()
            if (phase == Phase.MEASURE || phase == Phase.STUTTER) tickLog.add(server.tickCount, server.tickTimesNanos[server.tickCount % 100], end)
            phaseTicks++
            for (bot in bots) check(bot.failure == null) { "${bot.name}: ${bot.failure}" }
            fill()
            aim()
            when (phase) {
                Phase.JOIN -> join()
                Phase.WARMUP -> {
                    if (jfr && phaseTicks == maxOf(1, warmupTicks - JFR_LEAD)) recording = LiveServer.recording().also { it.start() }
                    comparison?.change(phaseTicks / SETTLING_TICKS % 2 == 1)
                    if (phaseTicks >= warmupTicks) measure(end)
                }
                Phase.SETTLE -> if (phaseTicks >= SETTLING_TICKS) {
                    traffic.take()
                    beginWindow(end)
                }
                Phase.MEASURE -> if (phaseTicks >= windowTicks) endWindow(end)
                Phase.PREPARE -> {
                    check(phaseTicks < Stutters.LIMIT) { "${causes[stutter].name} has nowhere to happen" }
                    if (causes[stutter].ready()) beginStutter(end)
                }
                Phase.STUTTER -> {
                    if (stutterDoneNanos == 0L && causes[stutter].done()) stutterDoneNanos = System.nanoTime() - stutterStart
                    if (phaseTicks >= Stutters.TICKS && stutterDoneNanos != 0L || phaseTicks >= Stutters.LIMIT) endStutter()
                }
                Phase.DONE -> Unit
            }
        }

        private fun join() {
            check(phaseTicks < JOIN_LIMIT) { "only ${server.playerList.playerCount} of $players bots joined within $JOIN_LIMIT ticks" }
            // A few logins per tick, like a busy server's restart.
            if (phaseTicks <= players) bots[phaseTicks - 1].connect(group)
            for (player in server.playerList.players) if (player.tickCount == 1) settle(player)
            if (server.playerList.playerCount < players || server.playerList.players.any { !it.connection.hasClientLoaded() || it.tickCount < 20 }) return
            println("CROWD_BENCH_READY ticks=$phaseTicks")
            next(Phase.WARMUP)
        }

        private fun measure(end: Long) {
            traffic.take()
            nextWindow(end)
        }

        private fun nextWindow(end: Long) {
            if (comparison != null) {
                comparison.change(comparison.changes(window))
                next(Phase.SETTLE)
                return
            }
            beginWindow(end)
        }

        private fun beginWindow(end: Long) {
            next(Phase.MEASURE)
            windowStart = end
            traffic.census.counting = true
            counters.begin()
        }

        private fun endWindow(end: Long) {
            traffic.census.counting = false
            val row = counters.end(tickLog.durations, tickLog.size, counters.world() + traffic.take() +
                linkedMapOf<String, Number?>("players_online" to server.playerList.playerCount) + WindowTiming(windowStart, tickLog).columns())
            if (window == 0) csv.line((listOf("window") + row.keys).joinToString(","))
            csv.line((listOf("$window") + row.values.map { formatValue(it) }).joinToString(","))
            rows.add(WindowCounters.json(row).apply {
                addProperty("window", window)
                if (comparison != null) addProperty("changed", comparison.changes(window))
            })
            comparison?.add(window, row)
            println("CROWD_BENCH_WINDOW window=$window " + row.entries.joinToString(" ") { (k, v) -> "$k=${formatValue(v)}" })
            window++
            tickLog.clear()
            if (window < windows) {
                nextWindow(end)
                return
            }
            comparison?.change(false)
            if (causes.isNotEmpty()) next(Phase.PREPARE) else finish()
        }

        private fun beginStutter(end: Long) {
            next(Phase.STUTTER)
            traffic.take()
            traffic.travellers.take()
            stutterTickEnd = end
            stutterEvent = Stutters.Window(causes[stutter].name).also { it.begin() }
            stutterDoneNanos = 0
            stutterStart = System.nanoTime()
            causes[stutter].run()
            stutterNanos = System.nanoTime() - stutterStart
        }

        /**
         * `cause_ms` is the cause's own work on the server thread, between two ticks; the ticks do not contain it. `done_ms` is
         * how long it took until what it asked for had happened, 0 if it did not. The delays are the crowd's; those of the players
         * who went to new terrain stand apart. `cycle_*` is the time from the end of one tick to the end of the next, beginning
         * with the cause, so it also tells what kept the server from starting a tick on time.
         */
        private fun endStutter() {
            stutterEvent?.commit()
            val ticks = tickLog.durations.copyOf(tickLog.size).also { it.sort() }
            val cycles = LongArray(tickLog.size) { tickLog.ends[it] - if (it == 0) stutterTickEnd else tickLog.ends[it - 1] }.also { it.sort() }
            val seen = traffic.take()
            val row = linkedMapOf<String, Any>("cause" to causes[stutter].name, "cause_ms" to stutterNanos / 1e6, "done_ms" to stutterDoneNanos / 1e6,
                "tick_max_ms" to ticks.last() / 1e6, "tick_p95_ms" to ticks[ticks.size * 95 / 100] / 1e6, "tick_mean_ms" to ticks.average() / 1e6,
                "cycle_max_ms" to cycles.last() / 1e6, "cycle_p95_ms" to cycles[cycles.size * 95 / 100] / 1e6, "cycle_mean_ms" to cycles.average() / 1e6)
            val away = traffic.travellers.take()
            for (column in listOf("update_gap_p99_ms", "update_gap_max_ms", "block_ack_p99_ms", "block_ack_max_ms")) row[column] = seen.getValue(column)
            for (column in listOf("update_gap_max_ms", "block_ack_max_ms")) row["travellers_$column"] = away.getValue(column)
            println("CROWD_BENCH_STUTTER " + row.entries.joinToString(" ") { (k, v) -> "$k=${if (v is Number) formatValue(v) else v}" })
            stutterRows.add(JsonObject().apply { row.forEach { (k, v) -> if (v is Number) addProperty(k, v) else addProperty(k, "$v") } })
            tickLog.clear()
            if (++stutter == causes.size) finish() else next(Phase.PREPARE)
        }

        private fun finish() {
            next(Phase.DONE)
            recording?.let {
                it.stop()
                it.dump(Path.of("live.jfr"))
                it.close()
            }
            csv.close()
            Files.newBufferedWriter(output.resolve("packets.csv")).use { out ->
                out.line("type,packets,bytes")
                traffic.census.lines().forEach { out.line(it) }
            }
            Files.newBufferedWriter(output.resolve("threads.csv")).use { out ->
                out.line("thread,cpu_ms,allocated_mb")
                counters.threadTotals.entries.sortedByDescending { it.value[0] }.forEach { (name, totals) ->
                    out.line("\"${name.replace("\"", "\"\"")}\",${formatValue(totals[0] / 1e6)},${formatValue(totals[1] / 1048576.0)}")
                }
            }
            val body = JsonObject().apply {
                addProperty("enabled", Vanadium.config().enabled)
                addProperty("players", players)
                addProperty("mobs", mobs)
                addProperty("items", items)
                addProperty("radius", radius)
                addProperty("warmupTicks", warmupTicks)
                addProperty("windowTicks", windowTicks)
                addProperty("clientThreads", clientThreads)
                addProperty("jfr", jfr)
                addProperty("viewDistance", server.playerList.viewDistance)
                addProperty("simulationDistance", server.playerList.simulationDistance)
                addProperty("compressionThreshold", server.compressionThreshold)
                addProperty("jvmArgs", ManagementFactory.getRuntimeMXBean().inputArguments.joinToString(" "))
                add("windowResults", rows)
                if (comparison != null) add("comparison", comparison.report())
                if (causes.isNotEmpty()) add("stutters", stutterRows)
            }
            val scheduler = VanadiumServer.instance()!!.scheduler()
            checkNotNull(PerformanceResults.publish(server, scheduler, "crowd-bench", body)) { "the crowd-bench result could not be saved" }
            println("CROWD_BENCH_PASSED windows=$windows")
            LiveServer.finish(server, "crowdBench")
        }

        private fun next(phase: Phase) {
            this.phase = phase
            phaseTicks = 0
        }
    }

    private companion object {
        /** Walking height of the live runs' flat world. */
        const val GROUND = -60
        const val JOIN_LIMIT = 2400
        const val JFR_LEAD = 100
        const val SETTLING_TICKS = 20

        /** Four animals, three villagers and three monsters in ten: wandering, fleeing and fighting. */
        val MOBS = listOf(EntityTypes.COW, EntityTypes.SHEEP, EntityTypes.PIG, EntityTypes.CHICKEN, EntityTypes.VILLAGER, EntityTypes.VILLAGER,
            EntityTypes.VILLAGER, EntityTypes.ZOMBIE, EntityTypes.ZOMBIE, EntityTypes.SKELETON)
    }
}
