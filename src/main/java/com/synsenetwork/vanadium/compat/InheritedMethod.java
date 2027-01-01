package com.synsenetwork.vanadium.compat;

/**
 * Whether a class leaves a vanilla method as it is. A fast path answers in the method's place only for such a class: a
 * mod's may override it.
 */
public final class InheritedMethod extends ClassValue<Boolean> {
    private final Class<?> owner;
    private final String name;
    private final Class<?>[] parameters;

    /** @param owner vanilla's class or interface with the method */
    public InheritedMethod(Class<?> owner, String name, Class<?>... parameters) {
        this.owner = owner;
        this.name = name;
        this.parameters = parameters;
        if (!this.isDeclaredIn(owner)) {
            throw new IllegalArgumentException(owner + " has no such method " + name);
        }
    }

    @Override
    protected Boolean computeValue(Class<?> type) {
        Class<?> current = type;
        while (current != null && current != this.owner) {
            if (this.isDeclaredIn(current)) {
                return false;
            }

            current = current.getSuperclass();
        }
        return true;
    }

    private boolean isDeclaredIn(Class<?> type) {
        try {
            type.getDeclaredMethod(this.name, this.parameters);
            return true;
        } catch (NoSuchMethodException _) {
            return false;
        }
    }
}
