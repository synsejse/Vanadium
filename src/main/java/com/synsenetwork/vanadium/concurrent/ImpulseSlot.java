package com.synsenetwork.vanadium.concurrent;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * An entity's inbox for pushes from other ticks ({@link Interactions#deferPush}). They add up in place, so a push
 * allocates nothing.
 *
 * <p>Guarded by a spin lock that is part of its state, so an entity has only one more object. It is held for a few
 * additions, with no call and no allocation in between, so spinning is always short.
 */
public final class ImpulseSlot {
    private static final int EMPTY = 0;
    private static final int LOCKED = 1;
    private static final int PENDING = 2;

    private static final VarHandle STATE;

    static {
        try {
            STATE = MethodHandles.lookup().findVarHandle(ImpulseSlot.class, "state", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** What applies the pushes that a slot held. */
    @FunctionalInterface
    public interface Receiver<T> {
        void push(T target, double x, double y, double z, boolean sync);
    }

    private volatile int state = EMPTY;
    private double x;
    private double y;
    private double z;
    private boolean sync;

    /** True when no push is pending or being added. */
    public boolean isEmpty() {
        return this.state == EMPTY;
    }

    /**
     * Adds a push. Returns whether the slot was empty: the caller then lists the entity for the end of the wave.
     *
     * @param sync whether clients have to hear of it at once
     */
    public boolean add(double x, double y, double z, boolean sync) {
        int before = this.state;
        while (before == LOCKED || !STATE.compareAndSet(this, before, LOCKED)) {
            Thread.onSpinWait();
            before = this.state;
        }

        this.x += x;
        this.y += y;
        this.z += z;
        this.sync |= sync;
        this.state = PENDING;
        return before == EMPTY;
    }

    /**
     * Empties the slot, then hands what it held to {@code receiver}, outside the lock. Returns false if it held
     * nothing.
     *
     * @param target handed on, so that the receiver doesn't have to capture it
     */
    public <T> boolean drain(T target, Receiver<T> receiver) {
        while (true) {
            if (this.isEmpty()) {
                return false;
            }
            if (STATE.compareAndSet(this, PENDING, LOCKED)) {
                break;
            }

            Thread.onSpinWait();
        }

        double x = this.x;
        double y = this.y;
        double z = this.z;
        boolean sync = this.sync;
        this.x = 0;
        this.y = 0;
        this.z = 0;
        this.sync = false;
        this.state = EMPTY;

        receiver.push(target, x, y, z, sync);
        return true;
    }
}
