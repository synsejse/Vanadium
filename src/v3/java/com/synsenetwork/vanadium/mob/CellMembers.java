package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Slot;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Some of the bodies in one cell of {@link MobCells}, at least one: their slots. Where they are exactly is only there,
 * so a body that moves within its cell leaves this as it is. Each change makes another object. Immutable. Any thread.
 */
final class CellMembers {
    static final Kind<CellMembers> KIND = Kind.inMemory(102, "mob cells");

    private final Slot<MobBody>[] bodies;

    private CellMembers(Slot<MobBody>[] bodies) {
        this.bodies = bodies;
    }

    /** An array can't be made of a generic type. */
    @SuppressWarnings("unchecked")
    static CellMembers of(Slot<MobBody> body) {
        return new CellMembers((Slot<MobBody>[]) new Slot<?>[] {body});
    }

    int size() {
        return this.bodies.length;
    }

    Slot<MobBody> body(int index) {
        return this.bodies[index];
    }

    CellMembers with(Slot<MobBody> body) {
        int size = this.bodies.length;
        Slot<MobBody>[] bodies = Arrays.copyOf(this.bodies, size + 1);
        bodies[size] = body;
        return new CellMembers(bodies);
    }

    /** Null if nobody is left. The same if the body isn't there, as in a plan that began with an old image of it. */
    @Nullable CellMembers without(Slot<MobBody> body) {
        int last = this.bodies.length - 1;
        for (int i = 0; i <= last; i++) {
            if (this.bodies[i] != body) {
                continue;
            }
            if (last == 0) {
                return null;
            }

            Slot<MobBody>[] bodies = Arrays.copyOf(this.bodies, last);
            if (i < last) {
                bodies[i] = this.bodies[last];
            }
            return new CellMembers(bodies);
        }
        return this;
    }
}
