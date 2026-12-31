package com.synsenetwork.vanadium.config;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One option of {@link VanadiumConfig}: a public instance field, by reflection. */
public record ConfigOption(Field field) {
    /** Every option, in declaration order. */
    public static final List<ConfigOption> ALL = Arrays.stream(VanadiumConfig.class.getDeclaredFields())
            .filter(field -> Modifier.isPublic(field.getModifiers()) && !Modifier.isStatic(field.getModifiers()))
            .map(ConfigOption::new).toList();

    /** What {@code /vanadium set} can change, by name and in declaration order. */
    public static final Map<String, ConfigOption> LIVE = live();

    /** All but the lists of types, and the number of workers, which needs a restart. */
    private static Map<String, ConfigOption> live() {
        Map<String, ConfigOption> live = new LinkedHashMap<>();
        for (ConfigOption option : ALL) {
            if (option.type() != List.class && !option.name().equals("workers")) {
                live.put(option.name(), option);
            }
        }
        return Collections.unmodifiableMap(live);
    }

    public String name() {
        return this.field.getName();
    }

    Class<?> type() {
        return this.field.getType();
    }

    /** What the config file says about it. */
    String comment() {
        return this.field.getAnnotation(Comment.class).value();
    }

    /** Its values, for suggestions; empty for a number. */
    public List<String> choices() {
        if (this.type() == boolean.class) {
            return List.of("on", "off");
        }
        return this.type().isEnum()
                ? Arrays.stream(this.type().getEnumConstants()).map(Object::toString).toList() : List.of();
    }

    /** As the config file has it: true or false, an integer, a text, or a list of texts. */
    public Object get(VanadiumConfig config) {
        Object value = this.read(config);
        return value instanceof Enum<?> ? value.toString() : value;
    }

    private Object read(VanadiumConfig config) {
        try {
            return this.field.get(config);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Option " + this.name() + " can't be read", e);
        }
    }

    void set(VanadiumConfig config, Object value) {
        try {
            this.field.set(config, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Option " + this.name() + " can't be written", e);
        }
    }

    /**
     * Sets it to what {@code text} says. Throws {@link IllegalArgumentException} with the reason if it can't be that,
     * and leaves it as it is.
     */
    public void change(VanadiumConfig config, String text) {
        Object previous = this.read(config);
        this.set(config, this.parse(text));
        try {
            config.validate();
        } catch (IllegalArgumentException e) {
            this.set(config, previous);
            throw e;
        }
    }

    /** {@code text} as a value of its type, which is no list; throws, naming the option, when it is none. */
    Object parse(String text) {
        String value = text.strip().toLowerCase(Locale.ROOT);
        String accepted;
        if (this.type() == boolean.class) {
            if (value.equals("true") || value.equals("on")) {
                return true;
            }
            if (value.equals("false") || value.equals("off")) {
                return false;
            }

            accepted = "true/false or on/off";
        } else if (this.type() == int.class) {
            try {
                return Integer.valueOf(value);
            } catch (NumberFormatException _) {
                accepted = "an integer";
            }
        } else {
            for (Object choice : this.type().getEnumConstants()) {
                if (choice.toString().equals(value)) {
                    return choice;
                }
            }

            accepted = "one of " + String.join(", ", this.choices());
        }
        throw new IllegalArgumentException(this.name() + " takes " + accepted + " (got '" + text + "')");
    }
}
