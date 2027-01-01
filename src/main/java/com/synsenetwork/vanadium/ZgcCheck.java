package com.synsenetwork.vanadium;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Warns on a server that runs with another collector than ZGC. */
final class ZgcCheck {
    private ZgcCheck() {
    }

    /** The names of this JVM's collectors. */
    static List<String> collectors() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().map(GarbageCollectorMXBean::getName).toList();
    }

    static boolean isUsingZgc(List<String> collectors) {
        return collectors.stream().anyMatch(collector -> collector.toUpperCase(Locale.ROOT).contains("ZGC"));
    }

    static void warnIfNotZgc(List<String> collectors, Consumer<String> log) {
        if (isUsingZgc(collectors)) {
            return;
        }

        String active = collectors.isEmpty() ? "unknown" : String.join(", ", collectors);
        log.accept(String.format(Locale.ROOT, """

                ========================================================================
                  [VANADIUM] WARNING: ZGC IS NOT ENABLED — PERFORMANCE WILL NOT BE OPTIMAL
                  Active garbage collector: %s
                  Vanadium's parallel worker threads allocate heavily across cores.
                  Vanadium supports only ZGC: stop-the-world collectors such as G1 pause
                  every worker at once and stall the tick.
                  Add -XX:+UseZGC to your server JVM flags (Generational ZGC on Java 25)
                  for sub-millisecond GC pauses and optimal tick latency.
                ========================================================================""", active));
    }
}
