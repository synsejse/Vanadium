package com.synsenetwork.vanadium.compat;

import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.function.Predicate;

/**
 * C2ME's filter around the entities that count for spawning, taken apart: only those in chunks that it simulates do. It
 * is read by reflection, since C2ME is not on the compile class path.
 *
 * @param entities all of them
 * @param predicate which of them count
 */
public record C2MESpawnFilter(Iterable<Entity> entities, Predicate<Entity> predicate) {
    /** Null when the mod is absent or its class has changed: then its filter is an iterable like any other. */
    private static final @Nullable Field DELEGATE = find("delegate");
    private static final @Nullable Field PREDICATE = find("predicate");

    /** Null if {@code entities} is something else. */
    @SuppressWarnings("unchecked")
    public static @Nullable C2MESpawnFilter of(Iterable<Entity> entities) {
        if (DELEGATE == null || PREDICATE == null || DELEGATE.getDeclaringClass() != entities.getClass()) {
            return null;
        }

        try {
            return new C2MESpawnFilter((Iterable<Entity>) DELEGATE.get(entities),
                    (Predicate<Entity>) PREDICATE.get(entities));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("C2ME's filter cannot be read", e);
        }
    }

    private static @Nullable Field find(String name) {
        try {
            Class<?> type = Class.forName("com.ishland.c2me.base.common.util.FilteringIterable", false,
                    C2MESpawnFilter.class.getClassLoader());
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException _) {
            return null;
        }
    }
}
