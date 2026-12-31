package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.TickThread;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.RandomSupport;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread state for {@code Level.randValue}, the LCG behind random-tick positions. Vanilla's
 * {@code getBlockRandomPos} and Lithium's random-tick and position shortcuts advance one field per level from every
 * parallel chunk tick, losing updates and correlating positions across chunks. {@code VanadiumMixinPlugin} rewrites
 * every read and write of the field in {@code Level} and {@code ServerLevel} to these calls, so each thread keeps its
 * own sequence with the same arithmetic. The level is ignored: the sequence was never observable.
 *
 * <p>Static, because the rewritten instructions have only a level at hand, which may be a client's. A worker's value is
 * on its {@link TickThread}, and the server thread's in a field: a {@code ThreadLocal} would be looked up twice per
 * random tick.
 */
public final class PerThreadRandValue {
    private static final ThreadLocal<int[]> VALUE = ThreadLocal.withInitial(() -> new int[] {uniqueValue()});

    /** The running server's, null while none runs. */
    private static volatile @Nullable Thread serverThread;

    /** The server thread's own. */
    private static int serverValue = uniqueValue();

    private PerThreadRandValue() {
    }

    private static int uniqueValue() {
        return (int) RandomSupport.generateUniqueSeed();
    }

    public static void setServerThread(@Nullable Thread thread) {
        serverThread = thread;
    }

    public static int get(@Nullable Level level) {
        Thread thread = Thread.currentThread();
        if (thread instanceof TickThread worker) {
            return worker.randValue;
        }
        return thread == serverThread ? serverValue : VALUE.get()[0];
    }

    public static void set(@Nullable Level level, int value) {
        Thread thread = Thread.currentThread();
        if (thread instanceof TickThread worker) {
            worker.randValue = value;
        } else if (thread == serverThread) {
            serverValue = value;
        } else {
            VALUE.get()[0] = value;
        }
    }
}
