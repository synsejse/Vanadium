package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Optional {@code -P} properties of a manual fixture: an absent property takes its default, and any value that is set
 * must be valid, so a typo fails before launch instead of silently measuring the default.
 */
final class StrictProperties {
    /** A property's value by its name, null for one that isn't set. */
    private final Function<String, @Nullable String> property;

    StrictProperties(Function<String, @Nullable String> property) {
        this.property = property;
    }

    String text(String name, String fallback) {
        return Objects.requireNonNullElse(this.property.apply(name), fallback);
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
        Integer value = this.optionalInteger(name, min, max);
        return value == null ? fallback : value;
    }

    /** Null when unset; a set value must still be an integer in the range. */
    @Nullable Integer optionalInteger(String name, int min, int max) {
        String text = this.property.apply(name);
        if (text == null) {
            return null;
        }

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

    /** The size of a JVM's heap, as {@code -Xmx} takes it. */
    String heap(String name, String fallback) {
        String size = this.text(name, fallback);
        if (!size.matches("[1-9][0-9]*[mMgG]")) {
            throw new IllegalArgumentException(name + " must look like 4g or 6144m, not '" + size + "'");
        }
        return size;
    }

    /** Entries written as {@code key=value,key=value}, none by default. */
    Map<String, String> assignments(String name) {
        Map<String, String> assignments = new LinkedHashMap<>();
        String text = this.property.apply(name);
        if (text == null) {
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

    /** Arguments with white space between them, none by default. */
    List<String> arguments(String name) {
        String text = this.text(name, "").strip();
        return text.isEmpty() ? List.of() : List.of(text.split("\\s+"));
    }
}
