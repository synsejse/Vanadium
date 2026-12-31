package com.synsenetwork.vanadium.config;

import org.jspecify.annotations.Nullable;
import oshi.SystemInfo;

import java.util.function.IntSupplier;

/**
 * System physical cores from Minecraft's cross-platform hardware library. Queried once per JVM, only for automatic
 * worker sizing; the result is capped by the JVM's available processor count.
 */
final class CpuTopology {
    /** Asks the hardware when it is first needed. */
    private static final class Detected {
        private static final @Nullable Integer CORES =
                detect(() -> new SystemInfo().getHardware().getProcessor().getPhysicalProcessorCount());
    }

    private CpuTopology() {
    }

    /** Null where the topology is unknown. */
    static @Nullable Integer cores() {
        return Detected.CORES;
    }

    /** Hardware/native access is optional: unsupported platforms retain the logical-processor fallback. */
    static @Nullable Integer detect(IntSupplier query) {
        try {
            int count = query.getAsInt();
            return count > 0 ? count : null;
        } catch (UnsupportedOperationException | SecurityException | LinkageError e) {
            return null;
        }
    }
}
