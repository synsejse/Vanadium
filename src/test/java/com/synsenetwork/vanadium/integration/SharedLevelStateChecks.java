package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What any thread of a wave may change in a level stays whole when several do so at the same time. */
final class SharedLevelStateChecks {
    private static final int THREADS = 4;
    private static final Duration LIMIT = Duration.ofSeconds(15);

    /** What each thread does, times. */
    private static final int ROUNDS = 4096;

    /** The x of chunks where nobody has been. */
    private static final int FAR_AWAY = 100_000;

    private static final Method MARK = Reflection.method(ChunkMap.class, "setChunkUnsaved", ChunkPos.class);
    private static final Method TICK = Reflection.method(ChunkMap.class, "tick", BooleanSupplier.class);
    private static final Field DIRTY = Reflection.field(ChunkMap.class, "chunksToEagerlySave");
    private static final Field BLOCK_EVENTS = Reflection.field(ServerLevel.class, "blockEvents");
    private static final Method LEGACY_NEXT = Reflection.method(LegacyRandomSource.class, "next", int.class);

    private final ServerLevel level;

    SharedLevelStateChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        this.checkDirtyChunks();
        this.checkBlockEvents();
        this.checkLegacyRandom();
    }

    /** Chunks that are marked for saving are all saved. */
    private void checkDirtyChunks() {
        ChunkMap map = this.level.getChunkSource().chunkMap;
        Threads.runTogether(THREADS, LIMIT, thread -> {
            for (int z = 0; z < ROUNDS; z++) {
                Reflection.call(MARK, map, new ChunkPos(FAR_AWAY + thread, z));
            }
        });
        // C2ME can replace vanilla eager saving. The regular chunk-map tick must also collect worker notifications
        // before C2ME's idle autosave scans the vanilla set.
        BooleanSupplier noTime = () -> false;
        Reflection.call(TICK, map, noTime);

        LongSet dirty = Reflection.get(DIRTY, map);
        for (int thread = 0; thread < THREADS; thread++) {
            for (int z = 0; z < ROUNDS; z++) {
                check(dirty.contains(ChunkPos.pack(FAR_AWAY + thread, z)),
                        "dirty chunk lost: " + thread + "/" + z);
            }
        }
    }

    /** All threads queue the same block events: each is there once, and goes with the area it is in. */
    private void checkBlockEvents() {
        Set<BlockEventData> events = Reflection.get(BLOCK_EVENTS, this.level);
        Threads.runTogether(THREADS, LIMIT, _ -> {
            for (int x = 0; x < ROUNDS; x++) {
                this.level.blockEvent(new BlockPos(x, 100, 0), Blocks.PISTON, 0, 0);
            }
        });
        check(events.size() == ROUNDS && Set.copyOf(events).size() == ROUNDS,
                "of " + ROUNDS + " block events " + events.size() + " are queued");

        this.level.clearBlockEvents(new BoundingBox(1, 100, 0, ROUNDS, 100, 0));
        check(events.equals(Set.of(new BlockEventData(BlockPos.ZERO.above(100), Blocks.PISTON, 0, 0))),
                "clearing an area left " + events.size() + " block events");
        events.clear();
    }

    /** {@code LegacyRandomSource} takes no lock for {@code next()}, and does not throw. */
    private void checkLegacyRandom() {
        check(!Modifier.isSynchronized(LEGACY_NEXT.getModifiers()),
                "LegacyRandomSource.next(int) is still synchronized");
        LegacyRandomSource shared = new LegacyRandomSource(12345);
        Threads.runTogether(THREADS, LIMIT, thread -> {
            for (int i = 0; i < 2 * ROUNDS; i++) {
                shared.nextInt(100);
                if (i % 64 == 0) {
                    shared.nextGaussian();
                }
                if (i % 1024 == 0) {
                    shared.setSeed(thread * 31L + i);
                }
            }
        });
    }
}
