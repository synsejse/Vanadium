package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.tick.IdleWorkers;
import com.synsenetwork.vanadium.tick.RegionGrid;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The options of {@code config/vanadium.toml} ({@link ConfigFile}): each public field is one key
 * ({@link ConfigOption}). Fields are public for the file, {@code /vanadium set} and the mixins, which read them on
 * every tick.
 */
public final class VanadiumConfig {
    @Comment("Master switch: false disables parallel ticking and optional optimizations; structural mixins, locks and "
            + "loaded-chunk lookups remain active")
    public boolean enabled = true;

    @Comment("Worker threads for parallel ticking. <= 0 = one per physical core this server may use, leaving one "
            + "logical processor for the server thread, which works alongside them (SMT siblings get no worker); two "
            + "thirds of the logical processors where the core count cannot be read. Positive values are clamped "
            + "between 2 and max(2, available logical processors). Takes effect on restart.")
    public int workers = 0;

    @Comment("Minimum distance, in chunks, between block-entity, chunk, scheduled-tick and spawning work that may run "
            + "at the same time (1 to 16). Regions adapt to the world automatically; this only sets the safety margin. "
            + "Entities are not affected: they tick everywhere at once. Applies next tick.")
    public int isolation = 2;

    @Comment("Tick entities in parallel: all of them in one wave, wherever they are. Each owns itself while it ticks, "
            + "and what entities do to each other is locked per interaction.")
    public boolean parallelEntities = true;

    @Comment("When an entity's tick throws during parallel entity ticking, log it and skip the rest of that tick "
            + "instead of stopping the server. An entity that fails 3 ticks in a row still stops it. false = vanilla "
            + "behaviour.")
    public boolean skipFailedEntityTicks = true;

    @Comment("Tick block entities in parallel")
    public boolean parallelBlockEntities = true;

    @Comment("Entity type IDs to tick on the server thread (namespace:type). Empty list disables rules.")
    public List<String> serialEntityTypes = new ArrayList<>();

    @Comment("Block entity type IDs to tick on the server thread (namespace:type). Empty list disables rules.")
    public List<String> serialBlockEntityTypes = new ArrayList<>();

    @Comment("Tick chunks (weather, random ticks) in parallel")
    public boolean parallelChunkTicks = true;

    @Comment("Run scheduled block and fluid ticks (redstone, fluid spread, leaf decay) in parallel")
    public boolean parallelScheduledTicks = true;

    @Comment("Run per-chunk natural mob spawning and the mob count in parallel. On dedicated servers, also skip the "
            + "mob count while spawn_mobs is false until something reads it (debug report, mods)")
    public boolean parallelSpawning = true;

    @Comment("Run entity tracking (movement/data packets to watching players) in parallel")
    public boolean parallelTracking = true;

    @Comment("Prepare chunk section packet data in parallel between world ticks")
    public boolean parallelChunkPackets = true;

    @Comment("Encode each player's packets in batches and write each batch at once, and encode a packet sent to "
            + "several players only once. false sends packet by packet through Minecraft's network pipeline.")
    public boolean batchPackets = true;

    @Comment("Tell clients about a mob's movement at its type's usual rate (most: every third tick) also while others "
            + "push it, and leave out the speed of walking mobs, which clients do not use. Cuts what a crowd sends to "
            + "less than half. false sends what Minecraft sends. Live next tick.")
    public boolean leanEntityUpdates = true;

    @Comment("Handle what players send as soon as it arrives while the server waits for its next tick, and answer at "
            + "once. false keeps it for the start of the next tick, as Minecraft does. Live next tick.")
    public boolean inputOnArrival = true;

    @Comment("Index crowded entity sections by cell so pushing and small box queries test only nearby entities")
    public boolean crowdedSectionIndex = true;

    @Comment("Use Vanadium's own versions of pathfinding, line of sight, suffocation, block and fluid contact, the "
            + "search for the nearest player and natural spawning: the same results as vanilla's without their "
            + "per-call allocations, except that players are found where they were when the entities began to tick. "
            + "false runs vanilla's code for them, including whatever other mods hook into it; try that first if a "
            + "modded mob or block misbehaves. Live next tick.")
    public boolean fastPaths = true;

    @Comment("Run structure, biome and POI searches asynchronously (/locate, explorer maps, Eyes of Ender, and dolphin "
            + "treasure searches) so chunk generation for locate does not stall server ticks. Live next call.")
    public boolean asyncLocate = true;

    @Comment("Whoever goes through a portal or respawns waits alone until the chunks there are loaded: they do not "
            + "tick and cannot be hurt until they arrive. If false, the whole server waits, as in vanilla. Live next "
            + "journey.")
    public boolean asyncPortals = true;

    @Comment("Run player data, advancements and stats disk writes asynchronously (serialized per file and drained on "
            + "shutdown) and preload them off-thread during login configuration. Live next call.")
    public boolean asyncPlayerIo = true;

    @Comment("When a tick runs out of time, leave what can wait for the next one: mobs, block entities, chunk ticks "
            + "and spawning take turns, and scheduled block and fluid ticks stay queued, while players and projectiles "
            + "always tick. Players then keep 20 TPS under a load that would slow down the whole server. false "
            + "finishes everything in every tick, as Minecraft does. Live next tick.")
    public boolean carryOver = true;

    @Comment("What worker threads and the server thread do between ticks. lean (default): nothing spins, the least "
            + "CPU. balanced: workers park and the server thread spins until the next tick, about one core while the "
            + "world has parallel work. hot: workers spin too; on a 72-thread Xeon VM every worker that ran then holds "
            + "a core (24 workers: 24 cores, against 11-25% each otherwise), and it halved 20 TPS tick times at times "
            + "when idle threads were slow, with little or no gain otherwise. Compare the modes on your own machine "
            + "with /vanadium profile. Live next tick.")
    public String idleWorkers = "lean";

    @Comment("Warn about waves exceeding this many milliseconds. 0 disables diagnostics; live next tick.")
    public int slowWaveMillis = 0;

    /** What the options of nearly the same name list, as of the last {@link #validate}. */
    private Set<Identifier> serialEntities = Set.of();
    private Set<Identifier> serialBlockEntities = Set.of();

    /** The types of the entities that tick on the server thread, besides those that always do. */
    public Set<Identifier> serialEntities() {
        return this.serialEntities;
    }

    /** The types of the block entities that tick on the server thread. */
    public Set<Identifier> serialBlockEntities() {
        return this.serialBlockEntities;
    }

    /** {@link #idleWorkers} as a mode. Parsed once per tick; the field is validated on load and by {@code set}. */
    public IdleWorkers idleWorkersMode() {
        IdleWorkers mode = IdleWorkers.parse(this.idleWorkers);
        if (mode == null) {
            throw new IllegalArgumentException("idleWorkers must be one of " + String.join(", ", IdleWorkers.NAMES)
                    + " (got '" + this.idleWorkers + "').");
        }
        return mode;
    }

    /**
     * For whoever changed an option: throws {@link IllegalArgumentException} naming the first invalid one, and puts the
     * lists of types into effect.
     */
    public void validate() {
        if (this.isolation < 1 || this.isolation > RegionGrid.MAX_ISOLATION) {
            throw new IllegalArgumentException("isolation must be within 1.." + RegionGrid.MAX_ISOLATION + " (got "
                    + this.isolation + ").");
        }
        if (this.slowWaveMillis < 0) {
            throw new IllegalArgumentException("slowWaveMillis must be >= 0");
        }

        this.idleWorkersMode();
        this.serialEntities = types("serialEntityTypes", this.serialEntityTypes);
        this.serialBlockEntities = types("serialBlockEntityTypes", this.serialBlockEntityTypes);
    }

    private static Set<Identifier> types(String option, List<String> names) {
        Set<Identifier> types = new HashSet<>();
        for (String name : names) {
            // Vanilla adds a namespace that is missing, and accepts an empty type.
            Identifier type = Identifier.tryParse(name);
            if (type == null || name.indexOf(':') <= 0 || name.endsWith(":")) {
                throw new IllegalArgumentException(option + " must list namespace:type IDs (got '" + name + "').");
            }

            types.add(type);
        }
        return types;
    }
}
