package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Chunks that several threads mark for saving at the same time are all saved. */
final class DirtyChunkChecks {
    private static final int THREADS = 4;
    private static final int CHUNKS = 4096;
    private static final int FAR_AWAY = 100_000;
    private static final Duration LIMIT = Duration.ofSeconds(15);
    private static final Method MARK = Reflection.method(ChunkMap.class, "setChunkUnsaved", ChunkPos.class);
    private static final Method TICK = Reflection.method(ChunkMap.class, "tick", BooleanSupplier.class);
    private static final Field DIRTY = Reflection.field(ChunkMap.class, "chunksToEagerlySave");

    private final ChunkMap map;

    DirtyChunkChecks(ServerLevel level) {
        this.map = level.getChunkSource().chunkMap;
    }

    void run() {
        Threads.runTogether(THREADS, LIMIT, thread -> {
            for (int z = 0; z < CHUNKS; z++) {
                Reflection.call(MARK, this.map, new ChunkPos(FAR_AWAY + thread, z));
            }
        });
        // C2ME can replace vanilla eager saving. The regular chunk-map tick must also collect worker notifications
        // before C2ME's idle autosave scans the vanilla set.
        BooleanSupplier noTime = () -> false;
        Reflection.call(TICK, this.map, noTime);

        LongSet dirty = Reflection.get(DIRTY, this.map);
        for (int thread = 0; thread < THREADS; thread++) {
            for (int z = 0; z < CHUNKS; z++) {
                check(dirty.contains(ChunkPos.pack(FAR_AWAY + thread, z)),
                        "dirty chunk lost: " + thread + "/" + z);
            }
        }
        System.out.println("DIRTY_CHUNK_CONCURRENCY_PASSED");
    }
}
