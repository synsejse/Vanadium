package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Optional {@code -P} properties of a fixture: an absent property takes its default, and any value that is set must be
 * valid, so a typo fails before launch instead of silently measuring the default. It keeps what it has read, for the
 * fixture in the server's JVM.
 */
final class StrictProperties {
    private static final String COLLECTOR_FLAG = "-XX:[+-]Use\\w+GC";

    /** A property's value by its name, null for one that isn't set. */
    private final Function<String, @Nullable String> property;

    /** What has been read, set or not. */
    private final Map<String, String> values = new LinkedHashMap<>();

    StrictProperties(Function<String, @Nullable String> property) {
        this.property = property;
    }

    /** The value of each property that has been read, by its name. */
    Map<String, String> values() {
        return this.values;
    }

    String text(String name, String fallback) {
        String value = Objects.requireNonNullElse(this.property.apply(name), fallback);
        this.values.put(name, value);
        return value;
    }

    String choice(String name, String fallback, List<String> choices) {
        String value = this.text(name, fallback);
        if (!choices.contains(value)) {
            throw new IllegalArgumentException(name + " must be one of " + choices + ", not '" + value + "'");
        }
        return value;
    }

    boolean flag(String name, boolean fallback) {
        String text = this.text(name, String.valueOf(fallback));
        return switch (text) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(name + " must be true or false, not '" + text + "'");
        };
    }

    int integer(String name, int fallback, int min, int max) {
        String text = this.text(name, String.valueOf(fallback));
        try {
            int value = Integer.parseInt(text);
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException _) {
            // Refused below, like a number out of range.
        }
        throw new IllegalArgumentException(
                name + " must be an integer in " + min + ".." + max + ", not '" + text + "'");
    }

    /** Null when unset; a set value must still be an integer in the range. */
    @Nullable Integer optionalInteger(String name, int min, int max) {
        return this.property.apply(name) == null ? null : this.integer(name, min, min, max);
    }

    /** A finite number above zero. */
    double factor(String name, double fallback) {
        String text = this.text(name, String.valueOf(fallback));
        try {
            double value = Double.parseDouble(text);
            if (value > 0 && Double.isFinite(value)) {
                return value;
            }
        } catch (NumberFormatException _) {
            // Refused below, like a number out of range.
        }
        throw new IllegalArgumentException(name + " must be a number above 0, not '" + text + "'");
    }

    /** The size of a JVM's heap, as {@code -Xmx} takes it. */
    String heap(String name, String fallback) {
        String size = this.text(name, fallback);
        if (!size.matches("[1-9][0-9]*[mMgG]")) {
            throw new IllegalArgumentException(name + " must look like 4g or 6144m, not '" + size + "'");
        }
        return size;
    }

    /** {@link #heap(String, String)} within limits, which are included. */
    String heap(String name, String fallback, int minGigabytes, int maxGigabytes) {
        String size = this.heap(name, fallback);
        int unit = size.length() - 1;
        double amount = Double.parseDouble(size.substring(0, unit));
        double gigabytes = Character.toLowerCase(size.charAt(unit)) == 'g' ? amount : amount / 1_024;
        if (gigabytes < minGigabytes || gigabytes > maxGigabytes) {
            throw new IllegalArgumentException(
                    name + " must be in " + minGigabytes + "g.." + maxGigabytes + "g, not '" + size + "'");
        }
        return size;
    }

    /** Entries written as {@code key=value,key=value}, none by default. */
    Map<String, String> assignments(String name) {
        Map<String, String> assignments = new LinkedHashMap<>();
        String text = this.text(name, "");
        if (text.isEmpty()) {
            return assignments;
        }

        for (String entry : text.split(",", -1)) {
            String[] sides = entry.split("=", -1);
            if (sides.length != 2) {
                throw new IllegalArgumentException(name + " must look like key=value,key=value, not '" + entry + "'");
            }

            assignments.put(sides[0].strip(), sides[1].strip());
        }
        return assignments;
    }

    /**
     * More arguments for the server's JVM with white space between them, none by default. They can't select a
     * collector: every run uses ZGC.
     */
    List<String> jvmArgs(String name) {
        String text = this.text(name, "").strip();
        List<String> args = text.isEmpty() ? List.of() : List.of(text.split("\\s+"));
        for (String arg : args) {
            if (arg.matches(COLLECTOR_FLAG)) {
                throw new IllegalArgumentException(
                        name + " must not select a collector ('" + arg + "'); every run uses ZGC");
            }
        }
        return args;
    }
}
