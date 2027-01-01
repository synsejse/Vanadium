package com.synsenetwork.vanadium.config

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.tick.IdleWorkers
import com.synsenetwork.vanadium.tick.RegionGrid
import net.minecraft.resources.Identifier

/** The explanation `config/vanadium.toml` gives above an option. */
@Target(AnnotationTarget.FIELD)
annotation class Comment(val value: String)

/**
 * Options of `config/vanadium.toml` ([ConfigFile]): each public field is one key. Fields are public for the file,
 * `/vanadium set` and the Java mixins.
 */
class VanadiumConfig {
    @field:Comment("Master switch: false disables parallel ticking and optional optimizations; structural mixins, locks and loaded-chunk lookups remain active")
    @JvmField var enabled = true

    @field:Comment("Worker threads for parallel ticking. <= 0 = one per physical core this server may use, leaving one "
            + "logical processor for the server thread, which works alongside them (SMT siblings get no worker); "
            + "two thirds of the logical processors where the core count cannot be read. Positive values are "
            + "clamped between 2 and max(2, available logical processors). Takes effect on restart.")
    @JvmField var workers = 0

    @field:Comment("Minimum distance, in chunks, between block-entity, chunk, scheduled-tick and spawning work that may "
            + "run at the same time (1 to 16). Regions adapt to the world automatically; this only sets the safety "
            + "margin. Entities are not affected: they tick everywhere at once. Applies next tick.")
    @JvmField var isolation = 2

    @field:Comment("Tick entities in parallel: all of them in one wave, wherever they are. Each owns itself while it "
            + "ticks, and what entities do to each other is locked per interaction.")
    @JvmField var parallelEntities = true

    @field:Comment("When an entity's tick throws during parallel entity ticking, log it and skip the rest of that tick "
            + "instead of stopping the server. An entity that fails 3 ticks in a row still stops it. false = vanilla behaviour.")
    @JvmField var skipFailedEntityTicks = true

    @field:Comment("Tick block entities in parallel")
    @JvmField var parallelBlockEntities = true

    @field:Comment("Entity type IDs to tick on the server thread (namespace:type). Empty list disables rules.")
    @JvmField var serialEntityTypes: MutableList<String> = ArrayList()

    @field:Comment("Block entity type IDs to tick on the server thread (namespace:type). Empty list disables rules.")
    @JvmField var serialBlockEntityTypes: MutableList<String> = ArrayList()

    @field:Comment("Tick chunks (weather, random ticks) in parallel")
    @JvmField var parallelChunkTicks = true

    @field:Comment("Run scheduled block and fluid ticks (redstone, fluid spread, leaf decay) in parallel")
    @JvmField var parallelScheduledTicks = true

    @field:Comment("Run per-chunk natural mob spawning and the mob count in parallel. On dedicated servers, also skip the "
            + "mob count while spawn_mobs is false until something reads it (debug report, mods)")
    @JvmField var parallelSpawning = true

    @field:Comment("Run entity tracking (movement/data packets to watching players) in parallel")
    @JvmField var parallelTracking = true

    @field:Comment("Prepare chunk section packet data in parallel between world ticks")
    @JvmField var parallelChunkPackets = true

    @field:Comment("Encode each player's packets in batches and write each batch at once, and encode a packet sent to "
            + "several players only once. false sends packet by packet through Minecraft's network pipeline.")
    @JvmField var batchPackets = true

    @field:Comment("Tell clients about a mob's movement at its type's usual rate (most: every third tick) also while others "
            + "push it, and leave out the speed of walking mobs, which clients do not use. Cuts what a crowd sends to "
            + "less than half. false sends what Minecraft sends. Live next tick.")
    @JvmField var leanEntityUpdates = true

    @field:Comment("Handle what players send as soon as it arrives while the server waits for its next tick, and answer at "
            + "once. false keeps it for the start of the next tick, as Minecraft does. Live next tick.")
    @JvmField var inputOnArrival = true

    @field:Comment("Index crowded entity sections by cell so pushing and small box queries test only nearby entities")
    @JvmField var crowdedSectionIndex = true

    @field:Comment("Use Vanadium's own versions of pathfinding, line of sight, suffocation, block and fluid contact, the "
            + "search for the nearest player and natural spawning: the same results as vanilla's without their per-call "
            + "allocations, except that players are found where they were when the entities began to tick. false runs "
            + "vanilla's code for them, including whatever other mods hook into it; try that first if a modded mob or "
            + "block misbehaves. Live next tick.")
    @JvmField var fastPaths = true

    @field:Comment("Run structure, biome and POI searches asynchronously (/locate, explorer maps, Eyes of Ender, and "
            + "dolphin treasure searches) so chunk generation for locate does not stall server ticks. Live next call.")
    @JvmField var asyncLocate = true

    @field:Comment("Whoever goes through a portal or respawns waits alone until the chunks there are loaded: they do not tick and "
            + "cannot be hurt until they arrive. If false, the whole server waits, as in vanilla. Live next journey.")
    @JvmField var asyncPortals = true

    @field:Comment("Run player data, advancements and stats disk writes asynchronously (serialized per file and "
            + "drained on shutdown) and preload them off-thread during login configuration. Live next call.")
    @JvmField var asyncPlayerIo = true

    @field:Comment("When a tick runs out of time, leave what can wait for the next one: mobs, block entities, chunk ticks "
            + "and spawning take turns, and scheduled block and fluid ticks stay queued, while players and projectiles "
            + "always tick. Players then keep 20 TPS under a load that would slow down the whole server. false finishes "
            + "everything in every tick, as Minecraft does. Live next tick.")
    @JvmField var carryOver = true

    @field:Comment("What worker threads and the server thread do between ticks. lean (default): nothing spins, the "
            + "least CPU. balanced: workers park and the server thread spins until the next tick, about one core "
            + "while the world has parallel work. hot: workers spin too; on a 72-thread Xeon VM every worker that "
            + "ran then holds a core (24 workers: 24 cores, against 11-25% each otherwise), and it halved 20 TPS "
            + "tick times at times when idle threads were slow, with little or no gain otherwise. Compare the modes "
            + "on your own machine with /vanadium profile. Live next tick.")
    @JvmField var idleWorkers = "lean"

    @field:Comment("Warn about waves exceeding this many milliseconds. 0 disables diagnostics; live next tick.")
    @JvmField var slowWaveMillis = 0

    @field:Comment("Include current task/type labels in slow-wave reports. Adds per-task overhead while diagnostics are enabled.")
    @JvmField var detailedTickDiagnostics = false

    @Transient private val entityRules = TypeRules()
    @Transient private val blockEntityRules = TypeRules()

    fun isSerialEntity(id: Identifier): Boolean = id in entityRules

    fun isSerialBlockEntity(id: Identifier): Boolean = id in blockEntityRules

    fun hasSerialEntityRules(): Boolean = !entityRules.isEmpty()

    /** Identity changes whenever the entity rules do, including across config reloads. */
    fun serialEntityRulesKey(): Any = entityRules.key

    fun hasSerialBlockEntityRules(): Boolean = !blockEntityRules.isEmpty()

    /** Identity changes whenever the block-entity rules do, including across config reloads. */
    fun serialBlockEntityRulesKey(): Any = blockEntityRules.key

    /** [idleWorkers] as a mode. Parsed once per tick; the field is validated on load and by `set`. */
    fun idleWorkersMode(): IdleWorkers = requireNotNull(IdleWorkers.parse(idleWorkers)) {
        "idleWorkers must be one of ${IdleWorkers.names.joinToString()} (got '$idleWorkers')."
    }

    /** Refresh once per tick so in-place list edits never add scans to individual ticker lookups. */
    fun refreshSerialRules() {
        entityRules.update(serialEntityTypes)
        blockEntityRules.update(serialBlockEntityTypes)
    }

    /** Throws [IllegalArgumentException] naming the first invalid option; compiles the serial type rules. */
    fun validate() {
        require(isolation in 1..RegionGrid.MAX_ISOLATION) { "isolation must be within 1..${RegionGrid.MAX_ISOLATION} (got $isolation)." }
        require(slowWaveMillis >= 0) { "slowWaveMillis must be >= 0" }
        require(IdleWorkers.parse(idleWorkers) != null) {
            "idleWorkers must be one of ${IdleWorkers.names.joinToString()} (got '$idleWorkers')."
        }
        refreshSerialRules()
    }

    companion object {
        /**
         * Auto uses one worker per system physical core, and leaves one available processor for the server
         * thread, which joins every wave: min(cores, available processors - 1), at least one. With SMT the server
         * thread takes a spare sibling and every core keeps a worker; without SMT it takes a core. Workers beyond
         * the cores share them with SMT siblings, mostly spin, and measured slower (48 of 72 threads: -11% in
         * combat). A CPU quota (cgroup `cpu.max`, `-XX:ActiveProcessorCount`) lowers the available processors and
         * caps the count the same way. Where the topology is unknown, auto keeps two thirds of the available
         * processors. Explicit values clamp to 2..max(2, available processors).
         */
        @JvmStatic
        fun resolveWorkers(): Int {
            val workers = Vanadium.config.workers
            return resolveWorkers(workers, Runtime.getRuntime().availableProcessors(), if (workers <= 0) CpuTopology.cores else null)
        }

        /** How `workers = 0` was resolved, for the startup log. */
        @JvmStatic
        fun describeAutoWorkers(): String {
            val processors = Runtime.getRuntime().availableProcessors()
            val cores = CpuTopology.cores ?: return "two thirds of $processors processors; core topology unknown"
            return "$cores system cores; $processors JVM processors"
        }

        /** [cores]: system physical cores; [availableProcessors] applies the JVM's process/quota limit. */
        internal fun resolveWorkers(workers: Int, availableProcessors: Int, cores: Int?): Int = when {
            workers > 0 -> workers.coerceIn(2, maxOf(2, availableProcessors))
            cores == null -> maxOf(1, availableProcessors * 2 / 3)
            else -> maxOf(1, minOf(cores, availableProcessors - 1))
        }
    }
}
