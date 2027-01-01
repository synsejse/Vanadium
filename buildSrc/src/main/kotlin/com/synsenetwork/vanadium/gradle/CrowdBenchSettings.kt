package com.synsenetwork.vanadium.gradle

/** `-Pcrowd.*` properties of the manual crowd benchmark (many real connections and mobs in one small area). */
class CrowdBenchSettings(property: (String) -> String?) {
    private val properties = StrictProperties(property)

    val players = properties.int("crowd.players", 60, 1..1_000)
    val mobs = properties.int("crowd.mobs", 800, 0..20_000)
    val items = properties.int("crowd.items", 100, 0..10_000)
    /** Half the side of the fenced square everyone stays in. */
    val radius = properties.int("crowd.radius", 24, 4..128)
    val warmupTicks = properties.int("crowd.warmup", 600, 1..1_000_000)
    val windowTicks = properties.int("crowd.window", 400, 20..1_000_000)
    val windows = properties.int("crowd.windows", 2, 1..1_000)
    val clientThreads = properties.int("crowd.clientThreads", 2, 1..64)
    /**
     * What happens after the windows to make the server stutter, as `cause,cause` or `all`: saves, joins, explosions, new
     * terrain. The bench refuses a name it does not know, and causes that take more players out of the crowd than it has.
     */
    val stutters = properties["crowd.stutters"].orEmpty()
    /** false runs the same crowd with `enabled = false` (structural mixins stay; not a no-mod control). */
    val enabled = properties.bool("crowd.enabled", true)
    val workers = properties.int("crowd.workers", 0, 0..1_024)
    val viewDistance = properties.int("crowd.viewDistance", 8, 3..32)
    val simulationDistance = properties.int("crowd.simulationDistance", 6, 3..32)
    /** Vanilla's `network-compression-threshold`; -1 turns compression off (as behind a proxy). */
    val compression = properties.int("crowd.compression", 256, -1..1_000_000)
    val heap = (properties["crowd.heap"] ?: "2g").also {
        require(it.matches(Regex("[1-9][0-9]*[mMgG]"))) { "crowd.heap must look like 4g or 6144m, not '$it'" }
    }
    /** More `vanadium.toml` entries for one arm of a comparison, as `key=value,key=value`. */
    val options: Map<String, String> = assignments("crowd.options")
    /**
     * Live options that every other window changes, as `key=value,key=value`. Both arms then share the server, the crowd and
     * whatever else the machine does, so a difference shows that two runs would drown in their own.
     */
    val compare: Map<String, String> = assignments("crowd.compare").also {
        require(it.isEmpty() || windows % 4 == 0) { "crowd.windows must be a multiple of 4 with crowd.compare" }
    }
    val extraJvmArgs: List<String> = properties["crowd.jvmArgs"]?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty()

    /** Joining takes up to two minutes; measured ticks are allowed a quarter of full speed. */
    val timeoutMinutes: Long get() = 8L + (warmupTicks.toLong() + windowTicks.toLong() * windows) / 300

    private fun assignments(name: String): Map<String, String> = properties[name]?.split(',')?.associate { entry ->
        val (key, value) = entry.split('=').also { require(it.size == 2) { "$name must look like key=value,key=value, not '$entry'" } }
        key.trim() to value.trim()
    }.orEmpty()

    fun expectedOutputs(): Map<String, Long> = linkedMapOf(
        "crowd-bench/windows.csv" to windows + 1L,
        "crowd-bench/threads.csv" to 2L,
        "crowd-bench/packets.csv" to 2L,
        "vanadium/results/crowd-bench-*.json" to 1L,
    )

    val jvmArgs: List<String> get() = listOf("-Xms$heap", "-Xmx$heap", MixedBenchSettings.ZGC) + extraJvmArgs

    val systemProperties: Map<String, String> get() = linkedMapOf(
        "vanadium.crowd.players" to "$players",
        "vanadium.crowd.mobs" to "$mobs",
        "vanadium.crowd.items" to "$items",
        "vanadium.crowd.radius" to "$radius",
        "vanadium.crowd.warmup" to "$warmupTicks",
        "vanadium.crowd.window" to "$windowTicks",
        "vanadium.crowd.windows" to "$windows",
        "vanadium.crowd.clientThreads" to "$clientThreads",
        "vanadium.crowd.stutters" to "$stutters",
        "vanadium.crowd.compare" to compare.entries.joinToString(",") { (key, value) -> "$key=$value" },
    )

    val liveSettings: LiveSettings get() = LiveSettings(
        serverProperties = linkedMapOf(
            // Offline mode, so the bots can log in; everything after authentication is the normal protocol.
            "online-mode" to "false",
            "white-list" to "false",
            "enforce-secure-profile" to "false",
            "difficulty" to "normal",
            // Twenty more join while the stutters are measured.
            "max-players" to "${players + 20}",
            "view-distance" to "$viewDistance",
            "simulation-distance" to "$simulationDistance",
            "network-compression-threshold" to "$compression",
            "max-tick-time" to "120000",
            "allow-flight" to "true",
        ),
        vanadium = linkedMapOf("enabled" to "$enabled", "workers" to "$workers") + options,
        c2meParallelism = null,
    )
}
