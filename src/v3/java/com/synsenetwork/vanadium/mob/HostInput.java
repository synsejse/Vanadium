package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * What the server thread tells a body's turns, in a slot of its own, so that neither makes the other try again. A turn
 * uses what is there and waits for nothing.
 *
 * @param impulse all pushes since the mob got its own turns, added up; {@link MobBody#impulse} says which are used
 * @param idle    whether no player has been near for long enough that it doesn't stroll
 * @param watched the eyes of a player near enough to look at, or null
 * @param centerX the middle of the square that turns keep to, as {@code centerZ}. The server thread moves it along
 * @param prey    whom a hostile mob hunts, or null
 */
record HostInput(Vec3 impulse, boolean idle, @Nullable Vec3 watched, double centerX, double centerZ,
                 @Nullable Prey prey) {
    static final Kind<HostInput> KIND = Kind.inMemory(101, "mob input");

    /** Half the side of the square, in blocks. */
    static final double RANGE = 16.0;

    /** Of a mob that hunts nobody. */
    HostInput(Vec3 impulse, boolean idle, @Nullable Vec3 watched, double centerX, double centerZ) {
        this(impulse, idle, watched, centerX, centerZ, null);
    }

    boolean isInRange(Vec3 position) {
        return Math.abs(position.x - this.centerX) <= RANGE && Math.abs(position.z - this.centerZ) <= RANGE;
    }
}
