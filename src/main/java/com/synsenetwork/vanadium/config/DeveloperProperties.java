package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.Vanadium;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;
import java.util.function.DoublePredicate;

/**
 * {@code -Dvanadium.*} developer and measurement inputs, read once per JVM. A malformed or out-of-range value never
 * silently changes behaviour: it logs a warning and the default applies. The overloads with a text and a warner are for
 * tests.
 */
public final class DeveloperProperties {
    private DeveloperProperties() {
    }

    /**
     * {@code name} as an integer from {@code least} to {@code most}; absent is {@code defaultValue}, and anything else
     * warns and is the default too.
     */
    public static long integer(String name, long defaultValue, long least, long most) {
        return integer(name, defaultValue, least, most, System.getProperty(name), Vanadium.LOGGER::warn);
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
        } catch (NumberFormatException _) {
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
        return number(name, defaultValue, expected, valid, System.getProperty(name), Vanadium.LOGGER::warn);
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
        } catch (NumberFormatException _) {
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
        return flag(name, defaultValue, System.getProperty(name), Vanadium.LOGGER::warn);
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
}
