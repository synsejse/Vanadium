package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * What idle workers do between ticks that leave slack. Chosen with {@code idleWorkers} in the config, or live with
 * {@code /vanadium set idleWorkers}.
 */
public enum IdleWorkers {
    /**
     * Workers park when a tick ends and wake when the next starts; the server thread spins through its wait for the
     * next tick ({@link ServerSpin}). About one core while ticks run parallel work.
     */
    BALANCED,

    /** Workers and the server thread spin through the gap between ticks: every worker that ran holds a core. */
    HOT,

    /** Nothing spins between ticks: workers park when a tick ends and wake when the next one starts. */
    LEAN;

    /** As the config writes them. */
    public static final List<String> NAMES = Arrays.stream(values()).map(IdleWorkers::configName).toList();

    public String configName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** Case-insensitive; null for anything else. */
    public static @Nullable IdleWorkers parse(String text) {
        for (IdleWorkers mode : values()) {
            if (mode.name().equalsIgnoreCase(text.strip())) {
                return mode;
            }
        }
        return null;
    }
}
