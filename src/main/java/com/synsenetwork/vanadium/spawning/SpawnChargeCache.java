package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.tick.TickThread;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import org.jspecify.annotations.Nullable;

/**
 * The mob whose spawning a thread checked last, and its charge: it is asked for again if the mob spawns. Vanilla keeps
 * this in {@code NaturalSpawner.SpawnState}, which the workers share. Each thread has its own.
 */
public final class SpawnChargeCache {
    private static final ThreadLocal<SpawnChargeCache> LOCAL = ThreadLocal.withInitial(SpawnChargeCache::new);

    private @Nullable EntityType<?> type;
    private @Nullable BlockPos pos;
    private double charge;

    private SpawnChargeCache() {
    }

    /** The calling thread's. */
    public static SpawnChargeCache get() {
        if (!(Thread.currentThread() instanceof TickThread worker)) {
            return LOCAL.get();
        }

        if (worker.spawnChargeCache == null) {
            worker.spawnChargeCache = new SpawnChargeCache();
        }
        return (SpawnChargeCache) worker.spawnChargeCache;
    }

    /** @param pos kept as it is, as in vanilla: the spawner moves it on to the next place it tries */
    public void set(EntityType<?> type, BlockPos pos, double charge) {
        this.type = type;
        this.pos = pos;
        this.charge = charge;
    }

    /** Whether {@link #charge} is that of a {@code type} at {@code pos}. */
    public boolean isFor(EntityType<?> type, BlockPos pos) {
        return type == this.type && pos.equals(this.pos);
    }

    public double charge() {
        return this.charge;
    }
}
