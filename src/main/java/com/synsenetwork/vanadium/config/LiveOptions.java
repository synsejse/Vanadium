package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.tick.IdleWorkers;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Runtime-only options for {@code /vanadium set}: booleans, integers and choices; worker count requires a restart. */
public final class LiveOptions {
    /** Text options {@code set} accepts, with their values. A text field not listed here is not a live option. */
    private static final Map<String, List<String>> CHOICES = Map.of("idleWorkers", IdleWorkers.NAMES);

    /** Options that never change live although their type would allow it. */
    private static final Set<String> RESTART_ONLY = Set.of("workers");

    /** By name, in declaration order. */
    private static final Map<String, ConfigOption> OPTIONS = live(ConfigOption.ALL, CHOICES.keySet());

    private LiveOptions() {
    }

    /**
     * What of {@code options} can change live: every boolean and integer except {@link #RESTART_ONLY}, and the texts
     * named in {@code choices}. Other types and other texts never can.
     */
    static Map<String, ConfigOption> live(List<ConfigOption> options, Set<String> choices) {
        Map<String, ConfigOption> live = new LinkedHashMap<>();
        for (ConfigOption option : options) {
            boolean settable = option.type() == boolean.class || option.type() == int.class
                    || option.type() == String.class && choices.contains(option.name());
            if (settable && !RESTART_ONLY.contains(option.name())) {
                live.put(option.name(), option);
            }
        }
        return Collections.unmodifiableMap(live);
    }

    public static Set<String> names() {
        return OPTIONS.keySet();
    }

    public static boolean isBoolean(String name) {
        ConfigOption option = OPTIONS.get(name);
        return option != null && option.type() == boolean.class;
    }

    /** The accepted values of a text option, for suggestions; null for any other option. */
    public static @Nullable List<String> choices(String name) {
        return CHOICES.get(name);
    }

    /** Null when there is no such option. */
    public static @Nullable Object get(VanadiumConfig config, String name) {
        ConfigOption option = OPTIONS.get(name);
        return option != null ? option.get(config) : null;
    }

    /** Null on success; restores the previous value and returns the reason on validation failure. */
    public static @Nullable String set(VanadiumConfig config, String name, String text) {
        ConfigOption option = OPTIONS.get(name);
        if (option == null) {
            return "unknown option '" + name + "'; live options: " + String.join(", ", names());
        }

        Object value = parse(option, text);
        if (value == null) {
            return name + " takes " + accepted(option);
        }

        Object previous = option.get(config);
        option.set(config, value);
        try {
            config.validate();
            return null;
        } catch (IllegalArgumentException e) {
            option.set(config, previous);
            return e.getMessage();
        }
    }

    /** {@code text} as a value of {@code option}, or null when it is none. */
    private static @Nullable Object parse(ConfigOption option, String text) {
        if (option.type() == boolean.class) {
            return switch (text.toLowerCase(Locale.ROOT)) {
                case "true", "on" -> true;
                case "false", "off" -> false;
                default -> null;
            };
        }
        if (option.type() == int.class) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException _) {
                return null;
            }
        }

        for (String choice : CHOICES.get(option.name())) {
            if (choice.equalsIgnoreCase(text)) {
                return choice;
            }
        }
        return null;
    }

    private static String accepted(ConfigOption option) {
        if (option.type() == boolean.class) {
            return "true/false or on/off";
        }
        return option.type() == int.class ? "an integer" : "one of " + String.join(", ", CHOICES.get(option.name()));
    }
}
