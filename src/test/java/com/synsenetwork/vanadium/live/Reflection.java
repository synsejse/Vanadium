package com.synsenetwork.vanadium.live;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Access to what vanilla and the other mods keep to themselves. A member that is missing fails the run: what looks at
 * it would prove nothing any more.
 */
public final class Reflection {
    private Reflection() {
    }

    public static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException e) {
            throw new AssertionError(owner.getName() + " has no field " + name, e);
        }
    }

    /** The field's value, as what the caller knows it to be. The target of a static field is null. */
    @SuppressWarnings("unchecked")
    public static <T> T get(Field field, @Nullable Object target) {
        try {
            return (T) field.get(target);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    public static void set(Field field, Object target, @Nullable Object value) {
        try {
            field.set(target, value);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    public static Method method(Class<?> owner, String name, Class<?>... parameters) {
        try {
            Method method = owner.getDeclaredMethod(name, parameters);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException e) {
            throw new AssertionError(owner.getName() + " has no such method " + name, e);
        }
    }

    /** What the method returns, as what the caller knows it to be. What it throws comes through as it is. */
    @SuppressWarnings("unchecked")
    public static <T> T call(Method method, @Nullable Object target, @Nullable Object... arguments) {
        try {
            return (T) method.invoke(target, arguments);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        } catch (InvocationTargetException e) {
            throw unwrapped(e);
        }
    }

    public static <T> Constructor<T> constructor(Class<T> type, Class<?>... parameters) {
        try {
            Constructor<T> constructor = type.getDeclaredConstructor(parameters);
            constructor.setAccessible(true);
            return constructor;
        } catch (NoSuchMethodException e) {
            throw new AssertionError(type.getName() + " has no such constructor", e);
        }
    }

    public static <T> T create(Constructor<T> constructor, @Nullable Object... arguments) {
        try {
            return constructor.newInstance(arguments);
        } catch (InstantiationException | IllegalAccessException e) {
            throw new AssertionError(e);
        } catch (InvocationTargetException e) {
            throw unwrapped(e);
        }
    }

    private static RuntimeException unwrapped(InvocationTargetException e) {
        return switch (e.getCause()) {
            case RuntimeException failure -> failure;
            case Error failure -> throw failure;
            default -> new IllegalStateException(e.getCause());
        };
    }
}
