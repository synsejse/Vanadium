package com.synsenetwork.vanadium.runtime;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Warns on a server that runs with another collector than ZGC. */
public final class ZgcCheck {
    private ZgcCheck() {
    }

    /** The names of this JVM's collectors. */
    public static List<String> collectors() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream().map(GarbageCollectorMXBean::getName).toList();
    }

    public static void warnIfNotZgc(List<String> collectors, Consumer<String> log) {
        if (collectors.stream().anyMatch(collector -> collector.toUpperCase(Locale.ROOT).contains("ZGC"))) {
            return;
        }

        String active = collectors.isEmpty() ? "unknown" : String.join(", ", collectors);
        log.accept("This server runs with another garbage collector than ZGC (" + active + "), which stops all workers "
                + "at once. Vanadium supports only ZGC: add -XX:+UseZGC to the JVM flags");
    }
}
