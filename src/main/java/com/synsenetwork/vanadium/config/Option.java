package com.synsenetwork.vanadium.config;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/** One option of {@link VanadiumConfig}: a public instance field that is not transient, by reflection. */
public record Option(Field field) {
    /** Every option, in declaration order. */
    public static final List<Option> ALL = of(VanadiumConfig.class);

    /** What {@code type} declares. The parameter lets tests pass a class with other fields. */
    static List<Option> of(Class<?> type) {
        List<Option> options = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isPublic(modifiers) && !Modifier.isStatic(modifiers) && !Modifier.isTransient(modifiers)) {
                options.add(new Option(field));
            }
        }
        return List.copyOf(options);
    }

    public String name() {
        return this.field.getName();
    }

    public Class<?> type() {
        return this.field.getType();
    }

    /** What the config file says about it, or null. */
    public @Nullable String comment() {
        Comment comment = this.field.getAnnotation(Comment.class);
        return comment != null ? comment.value() : null;
    }

    public Object get(VanadiumConfig config) {
        try {
            return this.field.get(config);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Option " + this.name() + " can't be read", e);
        }
    }

    public void set(VanadiumConfig config, Object value) {
        try {
            this.field.set(config, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Option " + this.name() + " can't be written", e);
        }
    }
}
