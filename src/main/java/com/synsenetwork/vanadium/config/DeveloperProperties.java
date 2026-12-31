package com.synsenetwork.vanadium.config;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.DoublePredicate;
import java.util.function.UnaryOperator;

/**
 * {@code -Dvanadium.*} developer and measurement inputs, read once per JVM. A malformed or out-of-range value never
 * silently changes behaviour: it logs a warning and the default applies, except for {@link #participantLimit}, which
 * stops the launch. The overloads with a text and a warner are for tests.
 */
public final class DeveloperProperties {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Removed JVM overrides, with what replaces them, or null where nothing does; setting one only logs a warning. */
    static final Map<String, @Nullable String> RETIRED = retired();

    private DeveloperProperties() {
    }

    private static Map<String, @Nullable String> retired() {
        Map<String, @Nullable String> retired = new LinkedHashMap<>();
        retired.put("vanadium.idleWorkers",
                "set idleWorkers in config/vanadium.toml or with /vanadium set idleWorkers");
        for (String name : List.of("workerSpinMicros", "callerSpinMicros", "serverSpinMicros", "callerWakes", "prewake",
                "prewakeLeadMicros", "prewakeGraceMicros")) {
            retired.put("vanadium." + name, null);
        }
        return Collections.unmodifiableMap(retired);
    }

    /**
     * {@code name} as an integer from {@code least} to {@code most}; absent is {@code defaultValue}, and anything else
     * warns and is the default too.
     */
    public static long integer(String name, long defaultValue, long least, long most) {
        return integer(name, defaultValue, least, most, System.getProperty(name), LOGGER::warn);
    }

    static long integer(String name, long defaultValue, long least, long most, @Nullable String text,
                        Consumer<String> warn) {
        if (text == null) {
            return defaultValue;
        }

        try {
            long value = Long.parseLong(text.strip());
            if (value >= least && value <= most) {
                return value;
            }
        } catch (NumberFormatException e) {
            // The warning below says so.
        }
        warn.accept("Ignoring -D" + name + "=" + text + ": expected an integer from " + least + " to " + most
                + "; using the default " + defaultValue);
        return defaultValue;
    }

    /**
     * {@code name} as a finite number that {@code valid} accepts, which {@code expected} describes for the warning;
     * absent is {@code defaultValue}, and anything else (malformed, NaN, infinite or rejected) warns and is the default
     * too.
     */
    public static double number(String name, double defaultValue, String expected, DoublePredicate valid) {
        return number(name, defaultValue, expected, valid, System.getProperty(name), LOGGER::warn);
    }

    static double number(String name, double defaultValue, String expected, DoublePredicate valid,
                         @Nullable String text, Consumer<String> warn) {
        if (text == null) {
            return defaultValue;
        }

        try {
            double value = Double.parseDouble(text.strip());
            if (Double.isFinite(value) && valid.test(value)) {
                return value;
            }
        } catch (NumberFormatException e) {
            // The warning below says so.
        }
        warn.accept("Ignoring -D" + name + "=" + text + ": expected " + expected + "; using the default "
                + defaultValue);
        return defaultValue;
    }

    /**
     * {@code name} as {@code true} or {@code false} (any case); absent is {@code defaultValue}, and anything else warns
     * and is the default too.
     */
    public static boolean flag(String name, boolean defaultValue) {
        return flag(name, defaultValue, System.getProperty(name), LOGGER::warn);
    }

    static boolean flag(String name, boolean defaultValue, @Nullable String text, Consumer<String> warn) {
        if (text == null) {
            return defaultValue;
        }

        String value = text.strip();
        if (value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(value);
        }

        warn.accept("Ignoring -D" + name + "=" + text + ": expected true or false; using the default " + defaultValue);
        return defaultValue;
    }

    /**
     * {@code name} as a participant limit: absent, empty or {@code auto} is null (no limit), a positive integer is the
     * limit. Anything else fails, {@code 0} included: it would read as both "no limit" and "no threads", and a mistyped
     * experiment must not quietly measure {@code auto}.
     */
    public static @Nullable Integer participantLimit(String name) {
        return participantLimit(name, System.getProperty(name));
    }

    static @Nullable Integer participantLimit(String name, @Nullable String text) {
        String value = text != null ? text.strip() : "";
        if (value.isEmpty() || value.equalsIgnoreCase("auto")) {
            return null;
        }

        try {
            int limit = Integer.parseInt(value);
            if (limit >= 1) {
                return limit;
            }
        } catch (NumberFormatException e) {
            // Fails below, with what is allowed.
        }
        throw new IllegalArgumentException(name + " must be 'auto' or a participant count of at least 1, the server "
                + "thread included (1 = inline on the server thread), not '" + text + "'");
    }

    /** Warns once for each {@link #RETIRED} property that is set: it was removed and is ignored. */
    public static void warnRetired() {
        warnRetired(System::getProperty, LOGGER::warn);
    }

    static void warnRetired(UnaryOperator<@Nullable String> property, Consumer<String> warn) {
        for (Map.Entry<String, @Nullable String> retired : RETIRED.entrySet()) {
            if (property.apply(retired.getKey()) == null) {
                continue;
            }

            String instead = retired.getValue() != null ? "; " + retired.getValue() : "";
            warn.accept("-D" + retired.getKey() + " was removed and is ignored" + instead);
        }
    }
}
