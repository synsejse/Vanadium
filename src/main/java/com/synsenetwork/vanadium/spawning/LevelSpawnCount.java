package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.stage.ChunkStage;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * One level's natural-spawn count ({@code NaturalSpawner.createState} in {@code ServerChunkCache.tickChunks}), owned by
 * its {@link ChunkStage} and skipped while nothing can use it.
 *
 * <p>Vanilla 26.3 counts every tick, even when {@code spawn_mobs} is false. The count then decides nothing: the spawn
 * categories are empty, so no chunk reads it, and custom spawners do not run. It is only stored as the chunk source's
 * {@code lastSpawnState}, which {@code getLastSpawnState} hands to the client debug screen (integrated servers), to
 * {@code /perf}'s debug report and to mods. On a dedicated server with {@code spawn_mobs} false, the tick therefore
 * stores an empty placeholder (with vanilla's spawnable chunk count) and counts nothing until the state is first read:
 * <ul>
 * <li>Read on the server thread outside a parallel wave, it is counted then, from the current entities, stored as
 * {@code lastSpawnState} and returned; vanilla's would be from the last chunk tick, before that tick's entity updates.
 * Every later tick counts like vanilla.
 * <li>Read anywhere else (another thread, or the server thread while workers run), nothing can count safely: it returns
 * null, as before the first tick, and every later tick counts like vanilla.
 * </ul>
 * Integrated servers always count: their client may draw the debug screen at any time.
 */
public final class LevelSpawnCount {
    /** A count that was skipped: what is stored in its place, and what it needs if somebody asks for it. */
    private record Deferred(NaturalSpawner.SpawnState placeholder, int chunkCount, NaturalSpawner.ChunkGetter chunks) {
    }

    private final ServerLevel level;
    private final TickScheduler scheduler;

    /** Set once the stored state has been read while deferred; from then on every tick counts. */
    private volatile boolean observed;

    /** Null when the stored state is a real one. */
    private volatile @Nullable Deferred deferred;

    public LevelSpawnCount(ServerLevel level, TickScheduler scheduler) {
        this.level = level;
        this.scheduler = scheduler;
    }

    /**
     * Replaces {@code tickChunks}' {@code createState}: vanilla's count without parallel spawning, else a parallel one
     * or none.
     */
    public NaturalSpawner.SpawnState prepare(int chunkCount, NaturalSpawner.ChunkGetter chunks,
                                             LocalMobCapCalculator localCaps) {
        VanadiumConfig config = Vanadium.config();
        if (!config.enabled || !config.parallelSpawning) {
            this.deferred = null;
            return NaturalSpawner.createState(chunkCount, this.level, chunks, localCaps);
        }
        if (this.observed || !this.level.getServer().isDedicatedServer()
                || this.level.getGameRules().get(GameRules.SPAWN_MOBS)) {
            this.deferred = null;
            return ParallelSpawnCount.count(this.scheduler, chunkCount, this.level, chunks, localCaps);
        }

        // Keep the placeholder compatible with other mods' wrappers around vanilla counting.
        NaturalSpawner.SpawnState placeholder =
                ParallelSpawnCount.createState(chunkCount, this.level, List.of(), chunks, localCaps);
        this.deferred = new Deferred(placeholder, chunkCount, chunks);
        return placeholder;
    }

    /**
     * What {@code getLastSpawnState} returns for the {@code stored} {@code lastSpawnState}: the stored state, unless it
     * is the placeholder; then the count it stands for, or null where none can be made (see the class comment). A
     * returned count replaces the placeholder in {@code lastSpawnState}.
     */
    public NaturalSpawner.@Nullable SpawnState observe(NaturalSpawner.@Nullable SpawnState stored) {
        Deferred skipped = this.deferred;
        if (skipped == null || stored != skipped.placeholder) {
            return stored;
        }

        this.observed = true;
        if (!this.level.getServer().isSameThread() || CurrentWave.isParallelWaveCaller()) {
            return null;
        }

        LocalMobCapCalculator localCaps = new LocalMobCapCalculator(this.level.getChunkSource().chunkMap);
        NaturalSpawner.SpawnState state =
                NaturalSpawner.createState(skipped.chunkCount, this.level, skipped.chunks, localCaps);
        this.deferred = null;
        return state;
    }
}
